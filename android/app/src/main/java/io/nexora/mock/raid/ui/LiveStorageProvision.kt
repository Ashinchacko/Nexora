package io.nexora.mock.raid.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.nexora.mock.StorageDevice
import io.nexora.mock.design.*
import io.nexora.mock.raid.provision.ProvisionDrive
import io.nexora.mock.raid.provision.ProvisionJob
import io.nexora.mock.raid.provision.ProvisionPlan
import io.nexora.mock.raid.provision.ProvisionState

private val storageName = Regex("[A-Za-z0-9][A-Za-z0-9 _.\\-]{0,47}")
private val storageToken = Regex("[A-Za-z0-9][A-Za-z0-9_.\\-]{0,47}")
private val purposes = linkedMapOf(
    "general" to "General storage", "temporary" to "Temporary storage",
    "application" to "Application storage", "media" to "Media storage",
    "backup" to "Backup destination", "custom" to "Custom storage",
)
private val snapshotPolicies = linkedMapOf(
    "skip" to "Skip protection", "recommended" to "Recommended", "minimal" to "Minimal",
    "advanced" to "Advanced", "custom" to "Custom schedule", "manual" to "Manual snapshots",
)
private val profileLabels = mapOf("single" to "Single drive", "raid1" to "RAID 1", "raid10" to "RAID 10")

internal fun ProvisionState.matchingDrive(device: StorageDevice): ProvisionDrive? =
    drives.singleOrNull {
        it.device == device.identifier && it.serial.isNotBlank() && it.serial == device.serial &&
            it.bytes == device.capacityBytes
    }

@Composable
internal fun ProvisionDriveSummary(drive: ProvisionDrive, telemetry: StorageDevice? = null) {
    SectionTitle(drive.model.ifBlank { drive.device })
    Field("Device", drive.device)
    Field("Serial", drive.serial.ifBlank { "Unavailable" })
    Field("Identifier", drive.id)
    Field("Raw capacity", formatBytes(drive.bytes))
    Field("Signatures", drive.signatures.joinToString("\n").ifBlank { "None detected" })
    Field("Mount status", drive.mounts.joinToString("\n").ifBlank { "Unmounted" })
    if (telemetry != null) {
        Field("Manufacturer", telemetry.vendor.ifBlank { "Unavailable" })
        Field("Drive type", telemetry.kind.ifBlank { "Unavailable" })
        Field("Connection", telemetry.transport.ifBlank { "Unavailable" })
        Field("SMART health", telemetry.health?.status.orEmpty().ifBlank { "Unavailable" })
    }
}

@Composable
internal fun ProvisionDriveAction(drive: ProvisionDrive, onInitialize: (() -> Unit)?) {
    if (!drive.eligible) {
        MetricLabel(drive.reasons.joinToString(" · ").ifBlank { "This drive is in use." })
    } else {
        MotionTextButton(onClick = { onInitialize?.invoke() }, enabled = onInitialize != null) {
            Text("Initialize drive")
        }
    }
}

private fun stageLabel(stage: String) = when (stage) {
    "validation", "validate", "validating" -> "Validating drives"
    "queue" -> "Registering server job"
    "prepare", "preparing" -> "Preparing devices"
    "format", "formatting", "mkfs" -> "Creating Btrfs filesystem"
    "subvolume" -> "Creating subvolume"
    "mount" -> "Mounting storage"
    "permissions" -> "Configuring access"
    "fstab" -> "Configuring persistent mounting"
    "snapshot", "snapshots" -> "Configuring snapshots"
    "verify", "verifying" -> "Verifying storage"
    "complete", "completed" -> "Provisioning finished"
    else -> null
}

private fun deletionStageLabel(stage: String) = when (stage) {
    "validation" -> "Validating the reviewed array"
    "queue" -> "Registering server job"
    "schedules" -> "Disabling associated schedules"
    "fstab_backup" -> "Backing up the mount configuration"
    "unmount" -> "Unmounting the array"
    "fstab" -> "Removing the persistent mount"
    "snapper" -> "Retiring local snapshot configuration"
    "signatures" -> "Removing filesystem signatures"
    "refresh" -> "Refreshing device inventory"
    "verification" -> "Verifying released drives"
    "complete" -> "RAID deletion finished"
    else -> stage.replace('_', ' ').replaceFirstChar { it.uppercase() }
}

@Composable
internal fun ProvisionJobCard(
    job: ProvisionJob, fresh: Boolean, onOpen: (() -> Unit)? = null, details: Boolean = false,
) {
    val status = when (job.status) {
        "queued" -> "Accepted"
        "running" -> "Running"
        "succeeded" -> "Completed"
        "failed" -> "Failed"
        "interrupted" -> "Interrupted"
        "partial" -> "Requires review"
        else -> "Unavailable"
    }
    StorageCard(onClick = onOpen) {
        SectionTitle(job.name)
        Field("Status", status)
        if (job.isDeletion) {
            Field("Operation", "Delete RAID array")
            Field("Stage", deletionStageLabel(job.stage))
            Field("Released drives", job.released.joinToString("\n").ifBlank { "None confirmed" })
        } else stageLabel(job.stage)?.let { Field("Stage", it) }
        Field("Mount path", job.target)
        job.fsid?.let { Field("Filesystem UUID", it) }
        job.total?.let { Field("Total capacity", formatBytes(it)) }
        job.available?.let { Field("Available", formatBytes(it)) }
        job.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        if (details) {
            job.dataPath?.let { Field("File access path", it) }
            val completed = if (job.isDeletion) job.completed.map(::deletionStageLabel).distinct()
                else job.completed.mapNotNull(::stageLabel).distinct()
            if (completed.isNotEmpty()) Field("Completed stages", completed.joinToString("\n"))
            if (job.isDeletion && job.status in setOf("partial", "failed", "interrupted")) {
                Text("Review the server job before attempting recovery. Reconnecting only checks the recorded result.",
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            } else if (job.formatStarted && job.status in setOf("partial", "failed", "interrupted")) {
                Text("Formatting started. Review the server state before taking further action.",
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        }
        if (!fresh) MetricLabel("Last known status")
    }
}

@Composable
internal fun LiveStorageProvision(
    state: ProvisionState,
    telemetry: List<StorageDevice>,
    account: String,
    singleId: String?,
    modifier: Modifier,
    onCancel: () -> Unit,
    onSubmit: (ProvisionPlan) -> Unit,
) {
    val single = singleId != null
    val singleDrive = state.drives.singleOrNull { it.id == singleId }
    var page by rememberSaveable { mutableIntStateOf(0) }
    var profile by rememberSaveable { mutableStateOf(if (single) "single" else "raid1") }
    var selected by rememberSaveable {
        mutableStateOf(ArrayList(listOfNotNull(singleDrive?.selectionKey())))
    }
    var name by rememberSaveable { mutableStateOf("") }
    var label by rememberSaveable { mutableStateOf("") }
    var mountName by rememberSaveable { mutableStateOf("") }
    var subvolume by rememberSaveable { mutableStateOf("data") }
    var purpose by rememberSaveable { mutableStateOf("general") }
    var snapshot by rememberSaveable { mutableStateOf("skip") }
    var calendar by rememberSaveable { mutableStateOf("*-*-* 03:00:00 UTC") }
    var daily by rememberSaveable { mutableStateOf("7") }
    var weekly by rememberSaveable { mutableStateOf("4") }
    var monthly by rememberSaveable { mutableStateOf("3") }
    var erase by rememberSaveable { mutableStateOf(false) }
    var confirmation by rememberSaveable { mutableStateOf("") }

    val eligible = state.drives.filter { it.eligible }
    val chosen = eligible.filter { it.selectionKey() in selected }
    val selectionValid = chosen.size in 1..16 && chosen.size == selected.size && when (profile) {
        "single" -> chosen.size == 1
        "raid10" -> chosen.size >= 4 && chosen.size % 2 == 0
        else -> chosen.size >= 2
    }
    val sName = name.trim()
    val suggested = sName.replace(' ', '_')
    val fsLabel = label.ifEmpty { suggested }
    val targetLeaf = mountName.ifEmpty { suggested }
    val target = "/Storage/$targetLeaf"
    val counts = listOf(daily, weekly, monthly).map { it.toIntOrNull() }
    val customValid = snapshot != "custom" || (
        calendar.trim().endsWith(" UTC") && counts.all { it != null && it in 0..200 } && counts.any { it != null && it > 0 }
        )
    val fieldsValid = storageName.matches(sName) && storageToken.matches(fsLabel) &&
        !fsLabel.equals("general_storage", ignoreCase = true) &&
        storageToken.matches(targetLeaf) && storageToken.matches(subvolume) && customValid
    val needsErase = chosen.any { it.signatures.isNotEmpty() }
    val live = state.fresh && !state.pendingAuthorization &&
        state.jobs.none { it.status in setOf("queued", "running") }
    val usable = usableCapacity(profile, chosen)
    val raw = rawCapacity(chosen)
    fun readings(drive: ProvisionDrive) = telemetry.singleOrNull { state.matchingDrive(it)?.id == drive.id }

    fun goBack() {
        if (page == 0) onCancel() else {
            page--
            erase = false
            confirmation = ""
        }
    }
    BackHandler { goBack() }
    Column(modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (single) "Initialize drive" else "Create RAID", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            MotionTextButton(onClick = onCancel) { Text("Cancel") }
        }
        if (!live) MetricLabel("Live drive eligibility is unavailable. Refresh storage before proceeding.")
        key(page) {
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when (page) {
                    0 -> {
                        if (!single) {
                            item {
                                NexoraSegments(listOf("RAID 1", "RAID 10"), if (profile == "raid10") 1 else 0,
                                    { profile = if (it == 1) "raid10" else "raid1" })
                                MetricLabel(if (profile == "raid10") "Select at least four drives in pairs." else "Select at least two drives.")
                            }
                            items(eligible, key = { it.id }) { drive ->
                                val choice = drive.selectionKey()
                                StorageCard {
                                    Row(
                                        Modifier.fillMaxWidth().toggleable(
                                            choice in selected, enabled = choice in selected || selected.size < 16,
                                            role = Role.Checkbox,
                                        ) { checked ->
                                            selected = ArrayList(if (checked) selected + choice else selected - choice)
                                        }.padding(vertical = 3.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        Checkbox(checked = choice in selected, onCheckedChange = null)
                                        Column(Modifier.weight(1f)) {
                                            Text(drive.model.ifBlank { drive.device })
                                            MetricLabel("${drive.device} · ${drive.serial} · ${formatBytes(drive.bytes)}")
                                            if (drive.signatures.isNotEmpty()) MetricLabel("Existing signatures detected")
                                        }
                                    }
                                }
                            }
                        } else {
                            singleDrive?.let { item { StorageCard { ProvisionDriveSummary(it, readings(it)) } } }
                        }
                        if (chosen.size != selected.size) item {
                            Text("A selected drive changed. Return to Storage and review the latest inventory.",
                                color = MaterialTheme.colorScheme.error)
                        }
                        item { CapacityEstimate(profile, chosen, raw, usable) }
                    }
                    1 -> {
                        item { SectionTitle("Storage configuration") }
                        item { ProvisionTextField("Storage name", name, { name = it }, 48) }
                        item { ProvisionTextField("Filesystem label", label, { label = it }, 48, suggested) }
                        item { ProvisionTextField("Mount directory name under /Storage", mountName, { mountName = it }, 48, suggested) }
                        item { ProvisionTextField("Subvolume", subvolume, { subvolume = it }, 48) }
                        if (sName.isNotEmpty() && !(storageName.matches(sName) && storageToken.matches(fsLabel) &&
                                storageToken.matches(targetLeaf) && storageToken.matches(subvolume))) item {
                            MetricLabel("Use letters, numbers, periods, underscores or hyphens. The display name can also contain spaces.")
                        }
                        if (fsLabel.equals("general_storage", ignoreCase = true)) item {
                            MetricLabel("Choose a different label. General_Storage is reserved for the installer.")
                        }
                        item { Field("Read-write access", account) }
                        item { ProvisionChoice("Storage purpose", purpose, purposes) { purpose = it } }
                        item { ProvisionChoice("Local snapshot protection", snapshot, snapshotPolicies) { snapshot = it } }
                        if (snapshot == "custom") {
                            item { ProvisionTextField("Systemd calendar in UTC", calendar, { calendar = it }, 96) }
                            item { ProvisionTextField("Daily retention", daily, { daily = it }, 3, number = true) }
                            item { ProvisionTextField("Weekly retention", weekly, { weekly = it }, 3, number = true) }
                            item { ProvisionTextField("Monthly retention", monthly, { monthly = it }, 3, number = true) }
                            if (!customValid) item { MetricLabel("Use a UTC calendar and retention counts from 0 to 200.") }
                        }
                    }
                    2 -> {
                        item {
                            StorageCard {
                                SectionTitle(sName)
                                Field("Filesystem label", fsLabel)
                                Field("Mount path", target)
                                Field("Subvolume", subvolume)
                                Field("Authorized user", account)
                                Field("Storage purpose", purposes.getValue(purpose))
                                Field("Snapshot protection", snapshotPolicies.getValue(snapshot))
                                if (snapshot == "custom") {
                                    Field("Schedule", calendar.trim())
                                    Field("Retention", "$daily daily · $weekly weekly · $monthly monthly")
                                }
                            }
                        }
                        item { CapacityEstimate(profile, chosen, raw, usable) }
                        items(chosen, key = { it.id }) { drive -> StorageCard { ProvisionDriveSummary(drive, readings(drive)) } }
                        item {
                            Text("All existing data on the selected drives will be permanently erased.",
                                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.titleSmall)
                        }
                        if (needsErase) item {
                            Row(
                                Modifier.fillMaxWidth().toggleable(erase, role = Role.Checkbox) { erase = it }.padding(vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Checkbox(erase, onCheckedChange = null)
                                Text("I authorize erasing the detected partitions and filesystem signatures.")
                            }
                        }
                        item {
                            ProvisionTextField("Type the storage name to confirm", confirmation, { confirmation = it }, 48)
                            MetricLabel("Linux administrator approval is required in the SSH terminal.")
                        }
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            if (page > 0) MotionTextButton(onClick = ::goBack) { Text("Back") }
            PrimaryButton(
                enabled = live && selectionValid && when (page) {
                    0 -> true
                    1 -> fieldsValid
                    else -> fieldsValid && confirmation == sName && (!needsErase || erase)
                },
                onClick = {
                    if (page < 2) page++ else onSubmit(ProvisionPlan(
                        profile = profile, name = sName, label = fsLabel, target = target,
                        subvolume = subvolume, purpose = purpose, snapshot = snapshot,
                        drives = chosen, erase = erase, confirmation = confirmation,
                        calendar = calendar.trim().takeIf { snapshot == "custom" },
                        daily = counts[0].takeIf { snapshot == "custom" },
                        weekly = counts[1].takeIf { snapshot == "custom" },
                        monthly = counts[2].takeIf { snapshot == "custom" },
                    ))
                },
            ) { Text(when (page) { 0 -> "Configure"; 1 -> "Review"; else -> "Authorize in SSH" }) }
        }
    }
}

private fun ProvisionDrive.selectionKey() = "$id:$revision"

private fun rawCapacity(drives: List<ProvisionDrive>) = drives.fold(0L) { total, drive ->
    if (Long.MAX_VALUE - total < drive.bytes) Long.MAX_VALUE else total + drive.bytes
}

private fun usableCapacity(profile: String, drives: List<ProvisionDrive>): Long? {
    val smallest = drives.minOfOrNull { it.bytes } ?: return null
    val raw = rawCapacity(drives)
    return when (profile) {
        "single" -> smallest
        "raid1" -> minOf(raw / 2, rawCapacity(drives.sortedByDescending { it.bytes }.drop(1)))
        else -> (drives.size / 2).let { pairs ->
            if (pairs == 0) 0L else smallest.coerceAtMost(Long.MAX_VALUE / pairs) * pairs
        }
    }
}

@Composable
private fun CapacityEstimate(profile: String, drives: List<ProvisionDrive>, raw: Long, usable: Long?) {
    StorageCard {
        Field("Configuration", profileLabels.getValue(profile))
        Field("Drives", drives.size.toString())
        Field("Raw capacity", formatBytes(raw.takeIf { drives.isNotEmpty() }))
        Field("Estimated usable before overhead", formatBytes(usable))
        Field("Filesystem overhead", "Varies with metadata and allocation")
        Field("Redundancy", if (profile == "single") "One data copy" else "Two data copies")
        if (profile == "single") MetricLabel("A standalone drive is vulnerable to physical drive failure.")
        if (drives.map { it.bytes }.distinct().size > 1) MetricLabel("Mixed drive sizes can leave unused capacity.")
    }
}

@Composable
private fun ProvisionTextField(
    title: String, value: String, onValue: (String) -> Unit, limit: Int,
    placeholder: String = "", number: Boolean = false,
) {
    OutlinedTextField(
        value, { onValue(if (number) it.filter { digit -> digit in '0'..'9' }.take(limit) else it.take(limit)) },
        modifier = Modifier.fillMaxWidth(), singleLine = true,
        label = { Text(title) },
        placeholder = { if (placeholder.isNotBlank()) Text(placeholder) },
        keyboardOptions = KeyboardOptions(keyboardType = if (number) KeyboardType.Number else KeyboardType.Text),
    )
}

@Composable
private fun ProvisionChoice(title: String, selected: String, labels: Map<String, String>, onSelect: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Column {
        Field(title, labels.getValue(selected))
        Box {
            MotionTextButton(onClick = { expanded = true }) { Text("Choose ${title.lowercase()}") }
            DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                labels.forEach { (key, label) ->
                    DropdownMenuItem(text = { Text(label) }, onClick = {
                        onSelect(key)
                        expanded = false
                    })
                }
            }
        }
    }
}
