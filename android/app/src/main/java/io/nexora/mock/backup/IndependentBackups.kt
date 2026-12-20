package io.nexora.mock.backup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.*
import io.nexora.mock.monitoring.InfoList
import io.nexora.mock.monitoring.MonitorPanel
import io.nexora.mock.monitoring.stampLabel
import java.time.Instant
import org.json.JSONObject

internal data class RegisteredBackup(
    val id: String, val name: String, val kind: String, val source: String, val destination: String,
    val calendar: String?, val next: Long?, val lastSuccess: Long?, val history: List<RegisteredRun>,
) {
    val system get() = source == "/"
    val local get() = kind == "snapshot"
    val latest get() = history.firstOrNull()
}

internal data class RegisteredRun(
    val id: String, val action: String, val status: String, val stage: String?, val artifact: String?, val started: Long?,
    val finished: Long?, val bytes: Long?, val error: String?, val verified: Boolean, val retentionWarning: Boolean,
    val manual: Boolean,
) {
    val label get() = when (status) {
        "running" -> when (stage) {
            "snapshotting" -> "Creating snapshot"
            "sending", "receiving" -> "Replicating"
            "backing_up" -> "Backing up"
            "verifying" -> "Verifying backup"
            "retention" -> "Applying retention"
            else -> "Checking source and destination"
        }
        "succeeded" -> if (action == "verify") "Verification passed" else "Completed"
        "failed" -> if (action == "verify") "Verification failed" else "Failed"
        "interrupted" -> "Interrupted"
        else -> "Unavailable"
    }
    val detail get() = when (error) {
        null -> null
        "destination_missing", "destination_absent", "destination_unavailable", "destination_not_mounted" -> "Backup destination unavailable."
        "destination_changed" -> "The approved destination filesystem changed."
        "destination_full", "insufficient_space", "destination_low_space" -> "The backup destination has insufficient space."
        "source_unavailable", "source_changed" -> "The configured source could not be verified."
        "repository_unavailable", "repository_changed", "repository_mismatch" -> "The backup repository could not be verified."
        "verification_failed" -> "Artifact verification failed."
        else -> "The server could not complete the backup operation."
    }
}

internal fun decodeRegisteredBackups(data: JSONObject): List<RegisteredBackup> {
    require(data.getInt("version") == 1)
    val jobs = data.getJSONArray("jobs")
    require(jobs.length() <= 24)
    return List(jobs.length()) { index ->
        val job = jobs.getJSONObject(index)
        val history = job.getJSONArray("history")
        val id = job.getString("id").also { require(it.matches(Regex("[a-z0-9][a-z0-9-]{0,31}"))) }
        RegisteredBackup(id, job.getString("label"), job.getString("kind"), job.getString("source"),
            job.getString("destination"), job.string("calendar"), job.number("next_at_ms"), job.number("last_success_ms"),
            List(minOf(8, history.length())) { i ->
                val run = history.getJSONObject(i)
                RegisteredRun(run.getString("id"), run.getString("action"), run.getString("status"),
                    run.string("stage"), run.string("artifact"), run.number("started_at_ms"),
                    run.number("finished_at_ms"), run.number("bytes"), run.string("error_code"),
                    run.optBoolean("verified"), run.optBoolean("retention_warning"), run.optBoolean("manual"))
            })
    }.distinctBy { it.id }
}

private fun JSONObject.string(key: String) = (opt(key) as? String)?.takeIf { it.isNotBlank() }
private fun JSONObject.number(key: String) = (opt(key) as? Number)?.toLong()?.takeIf { it >= 0 }
private fun Long?.timeLabel() = this?.let { stampLabel.format(Instant.ofEpochMilli(it)) } ?: "Unavailable"

@Composable
internal fun RegisteredBackups(
    system: Boolean, state: List<RegisteredBackup>?, canRun: Boolean, stale: Boolean,
    onOperation: (BackupOperation) -> Unit,
) {
    val jobs = state?.filter { it.system == system }.orEmpty()
    var confirm by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var expanded by remember { mutableStateOf<Set<String>>(emptySet()) }
    SectionTitle(if (system) "System protection jobs" else "Server protection jobs")
    if (jobs.isEmpty()) {
        MetricLabel(if (state == null) "Backup job status is unavailable."
            else if (system) "No system protection jobs are configured." else "No server backup sources are configured.")
        return
    }
    if (stale) MetricLabel("Showing the last verified backup report.")
    for (job in jobs) MonitorPanel {
        val running = job.latest?.status == "running"
        val available = canRun && !stale && !running
        InfoList(job.name, buildList {
            add("Protection" to when (job.kind) {
                "snapshot" -> "Local Snapper snapshot"
                "btrfs" -> "Independent Btrfs replica"
                else -> "Encrypted folder backup"
            })
            add("Source" to job.source)
            if (!job.local) add("Destination" to job.destination)
            add("Schedule" to (job.calendar ?: "Manual only"))
            if (job.calendar != null) add("Next operation" to job.next.timeLabel())
            add("Last successful run" to job.lastSuccess.timeLabel())
            add("Status" to (job.latest?.label ?: "Awaiting first run"))
            job.latest?.detail?.let { add("Result" to it) }
            job.latest?.bytes?.let { add("Transferred" to formatBytes(it)) }
            if (job.latest?.retentionWarning == true) add("Retention" to "Review the server’s retention policy.")
        })
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            MotionOutlinedButton(onClick = { confirm = job.id to false }, enabled = available) {
                Text(if (job.local) "Create snapshot now" else "Back up now")
            }
            if (!job.local) MotionTextButton(onClick = { confirm = job.id to true }, enabled = available) { Text("Verify") }
        }
        if (job.history.isNotEmpty()) {
            MotionTextButton(onClick = { expanded = if (job.id in expanded) expanded - job.id else expanded + job.id }) {
                Text(if (job.id in expanded) "Hide history" else "Show history")
            }
            if (job.id in expanded) job.history.forEach {
                MetricLabel(listOfNotNull(it.started.timeLabel(), it.label, it.artifact,
                    it.bytes?.let(::formatBytes)).joinToString(" · "))
                it.detail?.let { message -> MetricLabel(message) }
            }
        }
    }
    confirm?.let { (id, verify) ->
        val job = jobs.firstOrNull { it.id == id } ?: return@let
        NexoraDialog(onDismissRequest = { confirm = null },
            title = { Text(if (verify) "Verify this backup?" else "Start ${job.name}?") },
            text = { Text(if (job.local) "Scope is the local Snapper configuration for ${job.source}."
                else "Source: ${job.source}\nDestination: ${job.destination}\nThis operation runs on the server.") },
            dismissButton = { MotionTextButton(onClick = { confirm = null }) { Text("Cancel") } },
            confirmButton = { MotionTextButton(onClick = {
                confirm = null
                onOperation(BackupOperation.RegisteredJob(id, verify))
            }, enabled = canRun && !stale && job.latest?.status != "running") { Text("Continue") } })
    }
}
