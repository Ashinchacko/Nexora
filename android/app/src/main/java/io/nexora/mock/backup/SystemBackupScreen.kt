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
    val refreshing: Boolean = false,
    val error: String? = null,
    val canManage: Boolean = false,
    val canConfigure: Boolean = false,
    val canEditSettings: Boolean = false,
    val canAttach: Boolean = false,
    val busy: Boolean = false,
    val result: String? = null,
    val registeredBackups: List<RegisteredBackup>? = null,
    val canRunBackups: Boolean = false,
    val helperStatus: String? = null,
    val canRepair: Boolean = false,
    val canManageRegisteredSettings: Boolean = false,
    val timelineHourly: Boolean = false,
    val canCreateSnapshot: Boolean = false,
    val backgroundJob: BackgroundBackupJob? = null,
    val backgroundStatus: String? = null,
    val backgroundNotice: String? = null,
    val awaitingPassword: Boolean = false,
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
    data class ApplyRegisteredSettings(
        val id: String, val calendar: String?, val retention: Map<String, Int>? = null,
    ) : BackupOperation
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

private enum class BackupPage { Overview, Settings, Advanced }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SystemBackupScreen(
    state: BackupUi,
    onRefresh: () -> Unit,
    onOperation: (BackupOperation) -> Unit,
    onAttach: () -> Unit = {},
    modifier: Modifier = Modifier,
    onRepair: () -> Unit = {},
    backupAccount: String? = null,
    onBackupPassword: (CharArray?) -> Unit = { it?.fill('\u0000') },
) {
    var filter by rememberSaveable { mutableStateOf(SnapshotFilter.All) }
    var page by rememberSaveable { mutableStateOf(BackupPage.Overview) }
    var create by remember { mutableStateOf(false) }
    var configure by remember { mutableStateOf(false) }
    var actionId by remember { mutableStateOf<Long?>(null) }
    var detailsId by remember { mutableStateOf<Long?>(null) }
    var descriptionId by remember { mutableStateOf<Long?>(null) }
    var retentionId by remember { mutableStateOf<Long?>(null) }
    var confirmDelete by remember { mutableStateOf<List<Long>>(emptyList()) }
    var selection by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var revealedOperation by rememberSaveable { mutableStateOf<String?>(null) }
    val available = state.error == null && !state.busy
    val managing = available && state.canManage
    val snapshots = remember(state.snapshots) { state.snapshots.filter { it.id > 0 }.sortedByDescending { it.id } }
    val displayed = remember(snapshots, filter) { snapshots.filter(filter::matches) }
    val verifiedCreation = state.backgroundJob?.takeIf { it.success && it.snapshotId != null }
    LaunchedEffect(verifiedCreation?.id) {
        if (verifiedCreation != null && verifiedCreation.id != revealedOperation) {
            revealedOperation = verifiedCreation.id
            if (snapshots.none { it.id == verifiedCreation.snapshotId && filter.matches(it) }) {
                filter = SnapshotFilter.All
            }
        }
    }
    val selected = snapshots.filter { it.id in selection && it.canDelete }
    val settingsEditable = available && state.canEditSettings
    val jobs = state.registeredBackups.orEmpty()
    val manualJobs = jobs.filterNot { it.local }
    val jobsIdle = manualJobs.none { it.latest?.status in setOf("queued", "running") }
    val canCreate = state.canCreateSnapshot || available && state.canRunBackups && jobsIdle && manualJobs.isNotEmpty()
    BackHandler(enabled = page != BackupPage.Overview || selection.isNotEmpty()) {
        if (page != BackupPage.Overview) page = BackupPage.Overview else selection = emptySet()
    }

    NexoraRefreshBox(state.refreshing, onRefresh, modifier.fillMaxSize(), enabled = !state.awaitingPassword) {
        if (page == BackupPage.Settings) {
            SnapshotSettings(state.settings, state.settingValues, settingsEditable, { page = BackupPage.Overview },
                { onOperation(BackupOperation.ApplySettings(it)) }, Modifier, jobs = jobs,
                canEditJobs = available && state.canManageRegisteredSettings, onOperation = onOperation,
                operationStatus = state.result, onAttach = onAttach.takeIf { state.canAttach })
        } else if (page == BackupPage.Advanced) {
            AdvancedBackupDetails(state, jobs, backupAccount, { page = BackupPage.Overview },
                onRepair, onOperation, Modifier)
        } else {
            Column(Modifier.fillMaxSize().padding(horizontal = 14.dp)) {
                LazyColumn(contentPadding = PaddingValues(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (state.loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    item { BackupHealthOverview(state, jobs) }
                    if (state.error != null) item {
                        MotionTextButton(onClick = onRefresh, enabled = !state.refreshing && !state.awaitingPassword) { Text("Retry") }
                    }
                    item {
                        PrimaryButton(onClick = { create = true }, enabled = canCreate,
                            modifier = Modifier.fillMaxWidth()) { Text("Create backup now") }
                    }
                    if (state.backgroundStatus != null || state.backgroundNotice != null) {
                        item { BackgroundBackupProgress(state) }
                    }
                    if (state.busy || state.canAttach || jobs.any { it.latest?.status in setOf("queued", "running") }) item {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            jobs.filter { it.latest?.status in setOf("queued", "running") }.forEach { job ->
                                MetricLabel("${job.name} · ${job.latest?.label.orEmpty()}")
                            }
                            state.result?.takeIf { state.busy || state.canAttach }?.let { MetricLabel(it) }
                            if (state.canAttach) MotionOutlinedButton(onClick = onAttach) { Text("Open operation terminal") }
                        }
                    } else if (!state.canRepair && state.result != null) item {
                        MetricLabel(state.result)
                    }
                    if (state.canRepair) item {
                        state.helperStatus?.let { MetricLabel(it) }
                        MotionOutlinedButton(onClick = { page = BackupPage.Advanced }) { Text("Repair backup helper") }
                    }
                    if (state.canConfigure) item {
                        MotionOutlinedButton(onClick = { configure = true }, enabled = available) {
                            Text("Configure system snapshots")
                        }
                    }
                    item {
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            MotionTextButton(onClick = { page = BackupPage.Settings }) { Text("Settings") }
                            MotionTextButton(onClick = { page = BackupPage.Advanced }) { Text("Advanced details") }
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
                        Column {
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                                if (managing && snapshot.canDelete) Checkbox(
                                    checked = snapshot.id in selection,
                                    onCheckedChange = { checked ->
                                        selection = if (checked) selection + snapshot.id else selection - snapshot.id
                                    },
                                )
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    val title = if (snapshot.isTimeline && state.timelineHourly)
                                        "Hourly snapshot" else snapshot.title
                                    Text(title, style = MaterialTheme.typography.titleSmall)
                                    MetricLabel("#${snapshot.id} · ${snapshot.created} · ${snapshot.classification}")
                                }
                                MotionIconButton(onClick = { actionId = snapshot.id }) {
                                    Icon(painterResource(R.drawable.ic_more), "Restore point ${snapshot.id} actions", Modifier.size(20.dp))
                                }
                            }
                            HorizontalDivider()
                        }
                    }
                }
            }
        }
    }

    if (create && canCreate) ManualBackupSheet(canSnapshot = state.canCreateSnapshot,
        jobs = manualJobs.takeIf { state.canRunBackups && jobsIdle }.orEmpty(), onDismiss = { create = false },
        onOperation = { operation -> create = false; onOperation(operation) })
    if (state.awaitingPassword) BackupAdministratorDialog(backupAccount, onBackupPassword)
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

private val BackupSnapshot.isTimeline get() =
    cleanup.equals("timeline", true) || classification.equals("Automatic", true)

internal val BackupSnapshot.title: String get() = if (isTimeline) "Automatic snapshot"
    else description.takeUnless { it.isBlank() || it == "No description" } ?: "Snapshot #$id"
