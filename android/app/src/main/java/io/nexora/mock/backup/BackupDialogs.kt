package io.nexora.mock.backup

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.*
import io.nexora.mock.monitoring.InfoList

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ManualBackupSheet(
    system: Boolean, canSnapshot: Boolean, jobs: List<RegisteredBackup>, onDismiss: () -> Unit,
    onOperation: (BackupOperation) -> Unit,
) {
    var local by remember(canSnapshot) { mutableStateOf(canSnapshot) }
    var selected by remember(system) { mutableStateOf<String?>(null) }
    var description by remember { mutableStateOf("") }
    var retention by remember { mutableStateOf(BackupRetention.Normal) }
    val chosen = jobs.firstOrNull { it.id == selected }
    val effective = if (system && jobs.size == 1) jobs.single() else chosen
    val cleaned = description.trim()
    val validDescription = cleaned.isNotEmpty() && cleaned.toByteArray(Charsets.UTF_8).size <= 140 &&
        cleaned.none { it.isISOControl() }
    val enabled = if (local) canSnapshot && validDescription else effective != null || !system && jobs.isNotEmpty()
    NexoraBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionTitle("Create backup now")
            if (system) {
                if (canSnapshot) BackupChoice("Local snapshot", local) { local = true }
                if (jobs.isNotEmpty()) BackupChoice("Independent backup", !local) { local = false }
            }
            if (local) {
                OutlinedTextField(description, { if (it.length <= 140) description = it },
                    label = { Text("Snapshot description") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    isError = description.isNotEmpty() && !validDescription)
                RetentionChoices(retention) { retention = it }
            } else {
                if (!system) BackupChoice("All configured sources", selected == null) { selected = null }
                jobs.forEach { job ->
                    BackupChoice(job.application?.let { "$it · ${job.name}" } ?: job.name,
                        effective?.id == job.id) { selected = job.id }
                }
                effective?.takeUnless { it.local }?.destination?.takeIf(String::isUserVisibleBackupPath)?.let {
                    MetricLabel("Destination · $it")
                }
            }
            SheetActions(onDismiss, "Create backup", enabled) {
                when {
                    local -> onOperation(BackupOperation.Create(cleaned, retention))
                    effective != null -> onOperation(BackupOperation.RegisteredJob(effective.id, verify = false))
                    !system -> onOperation(BackupOperation.RunSources(jobs.map { it.id }))
                }
            }
        }
    }
}

@Composable
private fun BackupChoice(label: String, selected: Boolean, onSelect: () -> Unit) {
    Row(Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton, onClick = onSelect),
        verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, onClick = null)
        Spacer(Modifier.width(8.dp))
        Text(label)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SnapshotDescriptionSheet(
    title: String,
    initialDescription: String,
    retention: Boolean,
    onDismiss: () -> Unit,
    submit: (String, BackupRetention) -> Unit,
) {
    var description by remember(initialDescription) { mutableStateOf(initialDescription) }
    var selected by remember { mutableStateOf(BackupRetention.Normal) }
    val cleaned = description.trim()
    val valid = cleaned.isNotEmpty() && cleaned.toByteArray(Charsets.UTF_8).size <= 140 &&
        cleaned.none { it.isISOControl() }
    NexoraBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionTitle(title)
            OutlinedTextField(
                value = description, onValueChange = { if (it.length <= 140) description = it },
                label = { Text("Snapshot description") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                isError = description.isNotEmpty() && !valid,
                supportingText = { if (description.isNotEmpty() && !valid) Text("Enter a description within 140 UTF-8 bytes.") },
            )
            if (retention) RetentionChoices(selected) { selected = it }
            SheetActions(onDismiss, if (retention) "Create snapshot" else "Save", valid) {
                submit(cleaned, selected)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SnapshotRetentionSheet(
    snapshot: BackupSnapshot,
    onDismiss: () -> Unit,
    submit: (BackupRetention) -> Unit,
) {
    var selected by remember(snapshot) {
        mutableStateOf(BackupRetention.entries.firstOrNull { it.name.equals(snapshot.classification, true) }
            ?: BackupRetention.Normal)
    }
    NexoraBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionTitle("Change snapshot retention")
            Text("#${snapshot.id} · ${snapshot.title}")
            MetricLabel("Cleanup may remove snapshots that become eligible under the new policy.")
            RetentionChoices(selected) { selected = it }
            SheetActions(onDismiss, "Change retention", true) { submit(selected) }
        }
    }
}

@Composable
private fun RetentionChoices(selected: BackupRetention, onSelect: (BackupRetention) -> Unit) {
    SectionTitle("Snapshot retention")
    BackupRetention.entries.forEach { retention ->
        val detail = when (retention) {
            BackupRetention.Normal -> "Follows automatic number cleanup."
            BackupRetention.Important -> "Uses the separate important snapshot retention policy."
            BackupRetention.Permanent -> "Excluded from automatic retention cleanup."
        }
        Row(
            Modifier.fillMaxWidth().selectable(selected == retention, role = Role.RadioButton,
                onClick = { onSelect(retention) }).padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            RadioButton(selected = selected == retention, onClick = null)
            Column {
                Text(retention.name, style = MaterialTheme.typography.titleSmall)
                MetricLabel(detail)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SnapshotDeletionSheet(
    snapshots: List<BackupSnapshot>,
    onDismiss: () -> Unit,
    delete: () -> Unit,
) {
    NexoraBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionTitle(if (snapshots.size == 1) "Delete snapshot?" else "Delete ${snapshots.size} snapshots?")
            Text("Deletion permanently removes these restore points.")
            LazyColumn(Modifier.heightIn(max = 260.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(snapshots.size) { index ->
                    val snapshot = snapshots[index]
                    Text("#${snapshot.id} · ${snapshot.title}")
                    MetricLabel("${snapshot.created} · ${snapshot.classification} · ${snapshot.cleanup}")
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                MotionTextButton(onClick = onDismiss) { Text("Cancel") }
                MotionTextButton(onClick = delete) {
                    Text("Permanently delete", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

@Composable
private fun SheetActions(onDismiss: () -> Unit, label: String, enabled: Boolean, submit: () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        MotionTextButton(onClick = onDismiss) { Text("Cancel") }
        PrimaryButton(onClick = submit, enabled = enabled) { Text(label) }
    }
}

private val snapshotSettingLabels = linkedMapOf(
    "TIMELINE_CREATE" to "Hourly snapshots",
    "TIMELINE_CLEANUP" to "Timeline cleanup",
    "NUMBER_CLEANUP" to "Number cleanup",
    "TIMELINE_LIMIT_HOURLY" to "Hourly snapshots to retain",
    "TIMELINE_LIMIT_DAILY" to "Daily snapshots to retain",
    "TIMELINE_LIMIT_WEEKLY" to "Weekly snapshots to retain",
    "TIMELINE_LIMIT_MONTHLY" to "Monthly snapshots to retain",
    "TIMELINE_LIMIT_YEARLY" to "Yearly snapshots to retain",
    "NUMBER_LIMIT" to "Normal snapshots to retain",
    "NUMBER_LIMIT_IMPORTANT" to "Important snapshots to retain",
)
private val switchKeys = setOf("TIMELINE_CREATE", "TIMELINE_CLEANUP", "NUMBER_CLEANUP")

@Composable
internal fun SnapshotSettings(
    settings: List<Pair<String, String>>,
    current: Map<String, String>,
    canEdit: Boolean,
    onBack: () -> Unit,
    submit: (Map<String, String>) -> Unit,
    modifier: Modifier = Modifier,
    system: Boolean = true,
    jobs: List<RegisteredBackup> = emptyList(),
    canEditJobs: Boolean = false,
    onOperation: (BackupOperation) -> Unit = {},
    operationStatus: String? = null,
    onAttach: (() -> Unit)? = null,
) {
    val fields = remember(current) { snapshotSettingLabels.filterKeys(current::containsKey) }
    var changes by remember(current) { mutableStateOf(emptyMap<String, String>()) }
    var confirm by remember { mutableStateOf(false) }
    var schedule by remember { mutableStateOf<String?>(null) }
    val valid = changes.all { (key, value) -> validSnapshotSetting(key, value) }
    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { SectionTitle("Backup settings") }
                MotionTextButton(onClick = onBack) { Text("Back") }
            }
        }
        if (operationStatus != null || onAttach != null) item {
            operationStatus?.let { MetricLabel(it) }
            onAttach?.let { attach ->
                MotionOutlinedButton(onClick = attach) { Text("Open operation terminal") }
            }
        }
        if (system && !canEdit && settings.isNotEmpty()) item { InfoList("Snapper settings", settings) }
        if (system && canEdit && fields.isNotEmpty()) {
            fields.forEach { (key, label) -> item(key) {
                val value = changes[key] ?: current.getValue(key)
                fun record(newValue: String) {
                    changes = if (newValue == current[key]) changes - key else changes + (key to newValue)
                }
                if (key in switchKeys) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(label, Modifier.weight(1f))
                        Switch(checked = value == "yes", onCheckedChange = { record(if (it) "yes" else "no") })
                    }
                } else OutlinedTextField(value, { if (it.length <= 16) record(it) },
                    label = { Text(label) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    isError = key in changes && !validSnapshotSetting(key, value))
            } }
            item { PrimaryButton(onClick = { confirm = true }, enabled = valid && changes.isNotEmpty(),
                modifier = Modifier.fillMaxWidth()) { Text("Apply settings") } }
        }
        if (jobs.isNotEmpty()) item { SectionTitle("Registered schedules") }
        jobs.forEach { job -> item("schedule-${job.id}") {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(job.name, style = MaterialTheme.typography.titleSmall)
                MetricLabel(job.calendar ?: "Manual only")
                if (!job.local && job.destination.isUserVisibleBackupPath()) {
                    MetricLabel("Destination · ${job.destination}")
                }
                if (job.discoverManaged) MetricLabel("Schedule managed by Discover")
                else if (canEditJobs) MotionTextButton(onClick = { schedule = job.id }) { Text("Edit schedule") }
            }
        } }
    }
    jobs.firstOrNull { it.id == schedule }?.takeIf { canEditJobs && !it.discoverManaged }?.let { job ->
        RegisteredScheduleSheet(job, { schedule = null }) { calendar, retention ->
            schedule = null
            onOperation(BackupOperation.ApplyRegisteredSettings(job.id, calendar, retention))
        }
    }
    if (confirm && canEdit && valid && changes.isNotEmpty()) NexoraDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Apply snapshot settings?") },
        text = { Text("Automatic cleanup may permanently delete existing restore points that exceed the new retention policy.") },
        dismissButton = { MotionTextButton(onClick = { confirm = false }) { Text("Cancel") } },
        confirmButton = { MotionTextButton(onClick = { confirm = false; submit(changes) }) { Text("Apply") } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RegisteredScheduleSheet(
    job: RegisteredBackup, onDismiss: () -> Unit, submit: (String?, Map<String, Int>?) -> Unit,
) {
    var automatic by remember(job.id, job.calendar) { mutableStateOf(job.calendar != null) }
    var expression by remember(job.id, job.calendar) { mutableStateOf(job.calendar.orEmpty()) }
    val calendar = expression.trim().takeIf { automatic }
    val valid = !automatic || calendar?.let { it.isNotBlank() && it.length <= 96 && it.all { c -> c in ' '..'~' } } == true
    val periods = listOf("hourly", "daily", "weekly", "monthly", "yearly")
    var retention by remember(job.id, job.retention) { mutableStateOf(job.retention.mapValues { it.value.toString() }) }
    val initial = periods.associateWith { job.retention[it] ?: 0 }
    val counts = periods.associateWith { retention[it]?.toIntOrNull() ?: 0 }
    val changed = job.local && counts != initial
    NexoraBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionTitle(job.name)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Automatic backups", Modifier.weight(1f))
                Switch(checked = automatic, onCheckedChange = { automatic = it })
            }
            if (automatic) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for ((name, preset) in listOf("Daily" to "*-*-* 02:00:00 UTC", "Weekly" to "Mon *-*-* 02:00:00 UTC",
                        "Monthly" to "*-*-01 02:00:00 UTC")) {
                        FilterChip(expression == preset, onClick = { expression = preset }, label = { Text(name) })
                    }
                }
                OutlinedTextField(expression, { if (it.length <= 96) expression = it },
                    label = { Text("Custom schedule") }, placeholder = { Text("*-*-* 02:00:00 UTC") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
            }
            if (job.local) {
                Text("Snapshot retention", style = MaterialTheme.typography.titleSmall)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for ((label, values) in listOf(
                        "Minimal" to mapOf("daily" to 3, "weekly" to 2),
                        "Recommended" to mapOf("daily" to 7, "weekly" to 4, "monthly" to 2),
                        "Advanced" to mapOf("daily" to 14, "weekly" to 8, "monthly" to 6),
                    )) {
                        FilterChip(periods.all { counts[it] == (values[it] ?: 0) },
                            onClick = { retention = values.mapValues { it.value.toString() } }, label = { Text(label) })
                    }
                }
                periods.forEach { period ->
                    OutlinedTextField(retention[period] ?: "0", { value ->
                        if (value.length <= 3 && value.all { it in '0'..'9' }) retention = retention + (period to value)
                    }, label = { Text(period.replaceFirstChar { it.uppercase() }) }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(), isError = counts.getValue(period) > 200)
                }
                if (changed) MetricLabel("The next backup can remove eligible snapshots beyond these limits.")
            }
            val validRetention = !changed || counts.values.all { it in 0..200 } && counts.values.any { it > 0 }
            SheetActions(onDismiss, "Save settings", valid && validRetention && (calendar != job.calendar || changed)) {
                submit(calendar, counts.takeIf { changed })
            }
        }
    }
}

private fun validSnapshotSetting(key: String, value: String): Boolean = when (key) {
    in switchKeys -> value == "yes" || value == "no"
    in snapshotSettingLabels -> value.isNotEmpty() && value.all { it in '0'..'9' } &&
        value.toIntOrNull()?.let { it in 0..200 } == true
    else -> false
}
