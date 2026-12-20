package io.nexora.mock.backup

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import io.nexora.mock.R
import io.nexora.mock.design.*
import io.nexora.mock.monitoring.InfoList
import io.nexora.mock.monitoring.MonitorPanel

internal data class BackupUi(
    val health: List<Pair<String, String>> = emptyList(),
    val coverage: List<String> = emptyList(),
    val snapshots: List<BackupSnapshot> = emptyList(),
    val settings: List<Pair<String, String>> = emptyList(),
    val settingValues: Map<String, String> = emptyMap(),
    val loading: Boolean = true,
    val error: String? = null,
    val canManage: Boolean = false,
    val canConfigure: Boolean = false,
    val canEditSettings: Boolean = false,
    val canAttach: Boolean = false,
    val busy: Boolean = false,
    val result: String? = null,
    val registeredBackups: List<RegisteredBackup>? = null,
    val canRunBackups: Boolean = false,
)

internal data class BackupSnapshot(
    val id: Long,
    val description: String,
    val created: String,
    val type: String,
    val classification: String,
    val cleanup: String,
    val exclusive: String? = null,
    val canDelete: Boolean = true,
)

internal enum class BackupRetention { Normal, Important, Permanent }

internal sealed interface BackupOperation {
    data class Create(val description: String, val retention: BackupRetention) : BackupOperation
    data class EditDescription(val id: Long, val description: String) : BackupOperation
    data class SetRetention(val id: Long, val retention: BackupRetention) : BackupOperation
    data class Delete(val ids: List<Long>) : BackupOperation
    data class Compare(val id: Long) : BackupOperation
    data class RegisteredJob(val id: String, val verify: Boolean) : BackupOperation
    data object Configure : BackupOperation
    data class ApplySettings(val values: Map<String, String>) : BackupOperation
}

private enum class SnapshotFilter(val label: String) {
    All("All"), Automatic("Automatic"), Manual("Manual"), Important("Important"),
    Permanent("Permanent"), PreUpdate("Pre-update"), PostUpdate("Post-update");

    fun matches(snapshot: BackupSnapshot): Boolean = when (this) {
        All -> true
        Automatic -> snapshot.classification.equals(label, true) || snapshot.cleanup.equals("timeline", true)
        Manual -> snapshot.classification.equals(label, true)
        Important, Permanent -> snapshot.classification.equals(label, true)
        PreUpdate, PostUpdate -> snapshot.classification.equals(label, true)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SystemBackupScreen(
    state: BackupUi,
    onRefresh: () -> Unit,
    onOperation: (BackupOperation) -> Unit,
    onAttach: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var filter by rememberSaveable { mutableStateOf(SnapshotFilter.All) }
    var showSettings by rememberSaveable { mutableStateOf(false) }
    var create by remember { mutableStateOf(false) }
    var configure by remember { mutableStateOf(false) }
    var actionId by remember { mutableStateOf<Long?>(null) }
    var detailsId by remember { mutableStateOf<Long?>(null) }
    var descriptionId by remember { mutableStateOf<Long?>(null) }
    var retentionId by remember { mutableStateOf<Long?>(null) }
    var confirmDelete by remember { mutableStateOf<List<Long>>(emptyList()) }
    var selection by remember { mutableStateOf<Set<Long>>(emptySet()) }
    val available = state.error == null && !state.busy
    val managing = available && state.canManage
    val snapshots = remember(state.snapshots) { state.snapshots.filter { it.id > 0 }.sortedByDescending { it.id } }
    val displayed = remember(snapshots, filter) { snapshots.filter(filter::matches) }
    val selected = snapshots.filter { it.id in selection && it.canDelete }
    val settingsEditable = available && state.canEditSettings
    BackHandler(enabled = showSettings || selection.isNotEmpty()) {
        if (showSettings) showSettings = false else selection = emptySet()
    }

    if (showSettings) {
        SnapshotSettings(state.settings, state.settingValues, settingsEditable, { showSettings = false },
            { onOperation(BackupOperation.ApplySettings(it)) }, modifier)
    } else {
        Column(modifier.fillMaxSize().padding(horizontal = 14.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { SectionTitle("Backup") }
                MotionTextButton(onClick = onRefresh, enabled = !state.loading) {
                    Text("Refresh")
                }
            }
            NexoraSegments(listOf("System Backup", "Server Backup"), tab, { tab = it; selection = emptySet() },
                Modifier.fillMaxWidth())
            if (tab == 1) {
                LazyColumn(contentPadding = PaddingValues(vertical = 10.dp)) {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            state.error?.let { MetricLabel(it) }
                            if (state.canAttach) MotionOutlinedButton(onClick = onAttach) { Text("Open operation terminal") }
                            state.result?.let { MetricLabel(it) }
                            RegisteredBackups(false, state.registeredBackups, state.canRunBackups, state.error != null, onOperation)
                        }
                    }
                }
            } else LazyColumn(contentPadding = PaddingValues(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    Text("System snapshots protect against accidental changes and problematic updates, but do not replace an independent backup.",
                        style = MaterialTheme.typography.bodySmall)
                }
                if (state.loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                state.error?.let { message -> item {
                    MetricLabel(message)
                    if (state.health.isNotEmpty()) MetricLabel("Showing the last recorded server status.")
                } }
                if (state.health.isNotEmpty()) item { InfoList("System snapshot health", state.health) }
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        RegisteredBackups(true, state.registeredBackups, state.canRunBackups, state.error != null, onOperation)
                    }
                }
                if (state.coverage.isNotEmpty()) item {
                    MonitorPanel {
                        SectionTitle("Snapshot coverage")
                        state.coverage.forEach { MetricLabel(it) }
                        Text("A root snapshot is not a complete bootable recovery image.",
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (state.busy || state.result != null || state.canAttach) item {
                    MonitorPanel {
                        SectionTitle("Snapshot operation")
                        if (state.busy) MetricLabel("A request is pending on the server.")
                        state.result?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        if (state.canAttach) MotionOutlinedButton(onClick = onAttach) { Text("Open operation terminal") }
                    }
                }
                if (state.canManage) item {
                    PrimaryButton(onClick = { create = true }, enabled = managing, modifier = Modifier.fillMaxWidth()) {
                        Text("Create system snapshot")
                    }
                }
                if (state.canConfigure) item {
                    PrimaryButton(onClick = { configure = true }, enabled = available, modifier = Modifier.fillMaxWidth()) {
                        Text("Configure system snapshots")
                    }
                }
                if (state.settings.isNotEmpty() || state.canEditSettings) item {
                    MonitorPanel {
                        SectionTitle("Snapshot settings")
                        MotionTextButton(onClick = { showSettings = true }) { Text("Open snapshot settings") }
                    }
                }
                if (snapshots.isNotEmpty() || state.canManage) item {
                    SectionTitle("Restore points")
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SnapshotFilter.entries.forEach { option ->
                            FilterChip(selected = filter == option, onClick = { filter = option; selection = emptySet() },
                                label = { Text(option.label) })
                        }
                    }
                }
                if (selection.isNotEmpty()) item {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) { MetricLabel("${selected.size} selected") }
                        MotionTextButton(onClick = { selection = emptySet() }) { Text("Clear") }
                        MotionTextButton(onClick = { confirmDelete = selected.map(BackupSnapshot::id) },
                            enabled = managing && selected.isNotEmpty()) { Text("Delete selected") }
                    }
                }
                if (displayed.isEmpty() && (snapshots.isNotEmpty() || state.canManage) && !state.loading) {
                    item { MetricLabel("No matching restore points.") }
                }
                items(displayed, key = BackupSnapshot::id) { snapshot ->
                    MonitorPanel {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            if (managing && snapshot.canDelete) Checkbox(
                                checked = snapshot.id in selection,
                                onCheckedChange = { checked ->
                                    selection = if (checked) selection + snapshot.id else selection - snapshot.id
                                },
                            )
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(snapshot.title, style = MaterialTheme.typography.titleSmall)
                                MetricLabel("#${snapshot.id} · ${snapshot.created}")
                                MetricLabel("${snapshot.type} · ${snapshot.classification} · ${snapshot.cleanup}")
                                snapshot.exclusive?.let { MetricLabel("Exclusive space · $it") }
                            }
                            MotionIconButton(onClick = { actionId = snapshot.id }) {
                                Icon(painterResource(R.drawable.ic_more), "Restore point ${snapshot.id} actions", Modifier.size(20.dp))
                            }
                        }
                    }
                }
            }
        }
    }

    if (create && managing) SnapshotDescriptionSheet(
        title = "Create system snapshot", initialDescription = "", retention = true,
        onDismiss = { create = false }, submit = { description, retention ->
            create = false
            onOperation(BackupOperation.Create(description, retention))
        },
    )
    if (configure && state.canConfigure && available) NexoraDialog(
        onDismissRequest = { configure = false },
        title = { Text("Configure system snapshots?") },
        text = { Text("Nexora will open the server operation. Review it and authorize Snapper setup in the terminal.") },
        dismissButton = { MotionTextButton(onClick = { configure = false }) { Text("Cancel") } },
        confirmButton = { MotionTextButton(onClick = { configure = false; onOperation(BackupOperation.Configure) }) {
            Text("Continue")
        } },
    )
    snapshots.firstOrNull { it.id == actionId }?.let { snapshot ->
        NexoraBottomSheet(onDismissRequest = { actionId = null }) {
            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                SectionTitle(snapshot.title)
                MotionTextButton(onClick = { actionId = null; detailsId = snapshot.id }) { Text("View details") }
                if (managing) MotionTextButton(onClick = {
                    actionId = null
                    onOperation(BackupOperation.Compare(snapshot.id))
                }) { Text("Compare with current system") }
                if (managing && snapshot.canDelete) {
                    MotionTextButton(onClick = { actionId = null; descriptionId = snapshot.id }) { Text("Edit description") }
                    if (!snapshot.classification.equals("Important", true)) MotionTextButton(onClick = {
                        actionId = null
                        onOperation(BackupOperation.SetRetention(snapshot.id, BackupRetention.Important))
                    }) { Text("Mark as important") }
                    MotionTextButton(onClick = { actionId = null; retentionId = snapshot.id }) { Text("Change retention") }
                    MotionTextButton(onClick = {
                        actionId = null
                        confirmDelete = listOf(snapshot.id)
                    }) { Text("Delete snapshot") }
                }
            }
        }
    }
    snapshots.firstOrNull { it.id == detailsId }?.let { snapshot ->
        NexoraBottomSheet(onDismissRequest = { detailsId = null }) {
            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                InfoList("Restore point #${snapshot.id}", listOf(
                    "Description" to snapshot.title, "Created" to snapshot.created,
                    "Type" to snapshot.type, "Retention" to snapshot.classification, "Cleanup" to snapshot.cleanup,
                    "Exclusive space" to (snapshot.exclusive ?: "Unavailable"),
                ))
                MotionTextButton(onClick = { detailsId = null }) { Text("Close") }
            }
        }
    }
    snapshots.firstOrNull { managing && it.canDelete && it.id == descriptionId }?.let { snapshot ->
        SnapshotDescriptionSheet("Edit description", snapshot.description, retention = false,
            onDismiss = { descriptionId = null }, submit = { description, _ ->
                descriptionId = null
                onOperation(BackupOperation.EditDescription(snapshot.id, description))
            })
    }
    snapshots.firstOrNull { managing && it.canDelete && it.id == retentionId }?.let { snapshot ->
        SnapshotRetentionSheet(snapshot, { retentionId = null }) { retention ->
            retentionId = null
            onOperation(BackupOperation.SetRetention(snapshot.id, retention))
        }
    }
    val toDelete = snapshots.filter { it.id in confirmDelete && it.canDelete }
    if (managing && confirmDelete.isNotEmpty() && toDelete.size == confirmDelete.size) SnapshotDeletionSheet(
        toDelete, { confirmDelete = emptyList() }) {
            confirmDelete = emptyList()
            selection = emptySet()
            onOperation(BackupOperation.Delete(toDelete.map(BackupSnapshot::id)))
        }
}

internal val BackupSnapshot.title: String get() = description.ifBlank { "Snapshot #$id" }
