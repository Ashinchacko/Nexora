package io.nexora.mock.backup

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
    val application: String? = null,
    val retention: Map<String, Int> = emptyMap(),
) {
    val system get() = source == "/"
    val local get() = kind == "snapshot"
    val discoverManaged get() = kind == "application"
    val latest get() = history.firstOrNull()
}

internal data class RegisteredRun(
    val id: String, val action: String, val status: String, val stage: String?, val artifact: String?, val started: Long?,
    val finished: Long?, val bytes: Long?, val error: String?, val verified: Boolean, val retentionWarning: Boolean,
    val manual: Boolean,
    val operationId: String? = null,
) {
    val label get() = when (status) {
        "queued" -> "Queued"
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
    require(jobs.length() <= 25)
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
                    run.optBoolean("verified"), run.optBoolean("retention_warning"), run.optBoolean("manual"),
                    run.string("operation_id")?.takeIf(backgroundBackupId::matches))
            }, application = job.string("application"), retention = buildMap {
                val settings = job.optJSONObject("retention")
                for (key in listOf("hourly", "daily", "weekly", "monthly", "yearly")) {
                    settings?.number(key)?.takeIf { it <= 200 }?.let { put(key, it.toInt()) }
                }
            })
    }.distinctBy { it.id }
}

private fun JSONObject.string(key: String) = (opt(key) as? String)?.takeIf { it.isNotBlank() }
private fun JSONObject.number(key: String) = (opt(key) as? Number)?.toLong()?.takeIf { it >= 0 }
private fun Long?.timeLabel() = this?.let { stampLabel.format(Instant.ofEpochMilli(it)) } ?: "Unavailable"

private val essentialSystemLabels = setOf(
    "Status", "Last successful snapshot", "Next scheduled snapshot", "Restore points",
    "Automatic snapshots", "Filesystem free space",
)

internal fun String.isUserVisibleBackupPath() =
    !startsWith("/run/") && !startsWith("/proc/") && !startsWith("/sys/") &&
        !startsWith("/dev/") && !startsWith("/var/lib/systemd/") &&
        this !in setOf("/run", "/proc", "/sys", "/dev")

@Composable
internal fun BackupHealthOverview(state: BackupUi, system: Boolean, jobs: List<RegisteredBackup>) {
    val independent = jobs.filterNot { it.local }
    val fields = if (system) buildList {
        addAll(state.health.filter { (label, _) -> label in essentialSystemLabels }.map { (label, value) ->
            (if (label == "Filesystem free space") "Available storage" else label) to value
        })
        independent.forEach { job ->
            val location = job.destination.takeIf { it.isUserVisibleBackupPath() } ?: job.name
            add("Independent backup" to "$location · ${job.latest?.label ?: "Awaiting first run"}")
        }
    } else buildList {
        val status = when {
            state.registeredBackups == null -> "Unavailable"
            jobs.isEmpty() -> "No configured sources"
            jobs.any { it.latest?.status in setOf("queued", "running") } -> "Backup in progress"
            jobs.any { it.latest?.status in setOf("failed", "interrupted") } -> "Needs attention"
            jobs.any { it.lastSuccess == null } -> "Awaiting first backup"
            else -> "Configured"
        }
        add("Status" to status)
        if (jobs.isNotEmpty()) {
            add("Last backup" to jobs.mapNotNull { it.lastSuccess }.maxOrNull().timeLabel())
            val next = jobs.mapNotNull { it.next }.minOrNull()
            add("Next scheduled backup" to if (jobs.all { it.calendar == null }) "Manual only" else next.timeLabel())
        }
        val apps = jobs.mapNotNull { it.application }.distinct()
        if (apps.isNotEmpty()) add("Protected applications" to apps.joinToString("\n"))
        val folders = jobs.filter { it.kind == "folder" && it.application == null }
            .map { it.source.takeIf(String::isUserVisibleBackupPath) ?: it.name }.distinct()
        if (folders.isNotEmpty()) add("Selected folders" to folders.joinToString("\n"))
        val destinations = independent.mapNotNull { it.destination.takeIf(String::isUserVisibleBackupPath) }.distinct()
        if (destinations.isNotEmpty()) add("Backup destination" to destinations.joinToString("\n"))
    }
    if (fields.isNotEmpty()) InfoList("Backup health", fields)
    if (state.error != null) MetricLabel(state.error)
}

@Composable
internal fun AdvancedBackupDetails(
    state: BackupUi, system: Boolean, jobs: List<RegisteredBackup>, account: String?, onBack: () -> Unit,
    onRepair: () -> Unit, onOperation: (BackupOperation) -> Unit, modifier: Modifier,
) {
    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { SectionTitle("Advanced details") }
                MotionTextButton(onClick = onBack) { Text("Back") }
            }
        }
        item {
            InfoList("SSH helper", buildList {
                add("Status" to (state.helperStatus ?: "Unavailable"))
                account?.let { add("Enrolled account" to it) }
                state.error?.let { add("Report" to it) }
                state.result?.let { add("Latest operation" to it) }
            })
        }
        if (state.canRepair) item {
            MonitorPanel {
                SectionTitle("Repair on Arch")
                MetricLabel("Run from a trusted Nexora checkout on the server, then refresh the backup status.")
                account?.let {
                    SelectionContainer { Text("sudo bash deploy/backup/repair.sh $it") }
                }
                MotionOutlinedButton(onClick = onRepair) { Text("Open SSH terminal") }
            }
        }
        if (system && state.health.isNotEmpty()) item {
            InfoList("Snapper and filesystem", state.health.filter { (label, _) -> label !in essentialSystemLabels })
        }
        if (system && state.coverage.isNotEmpty()) item {
            MonitorPanel {
                SectionTitle("System recovery coverage")
                MetricLabel("Included · files in the root subvolume")
                MetricLabel("Excluded · separate mounts and nested subvolumes")
                state.coverage.filter { it.startsWith("/") && it.substringBefore(" · ").isUserVisibleBackupPath() }
                    .forEach { MetricLabel(it) }
            }
        }
        if (jobs.isNotEmpty()) item {
            RegisteredBackups(system, jobs, state.canRunBackups && !state.busy, state.error != null, onOperation)
        }
    }
}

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
        val running = job.latest?.status in setOf("queued", "running")
        val available = canRun && !stale && !running
        InfoList(job.name, buildList {
            add("Protection" to when (job.kind) {
                "snapshot" -> "Local Snapper snapshot"
                "btrfs" -> "Independent Btrfs replica"
                "application" -> job.application ?: "Application backup"
                else -> "Encrypted folder backup"
            })
            if (job.source.isUserVisibleBackupPath()) add("Source" to job.source)
            if (!job.local && job.destination.isUserVisibleBackupPath()) add("Destination" to job.destination)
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
            if (!job.local && !job.discoverManaged) {
                MotionTextButton(onClick = { confirm = job.id to true }, enabled = available) { Text("Verify") }
            }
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
            text = { Text(if (job.local) "Create a snapshot for ${job.name}."
                else job.destination.takeIf(String::isUserVisibleBackupPath)?.let { "Destination: $it" } ?: job.name) },
            dismissButton = { MotionTextButton(onClick = { confirm = null }) { Text("Cancel") } },
            confirmButton = { MotionTextButton(onClick = {
                confirm = null
                onOperation(BackupOperation.RegisteredJob(id, verify))
            }, enabled = canRun && !stale && job.latest?.status !in setOf("queued", "running")) { Text("Continue") } })
    }
}
