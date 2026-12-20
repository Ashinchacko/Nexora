package io.nexora.mock.raid.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.nexora.mock.StorageDevice
import io.nexora.mock.design.*
import io.nexora.mock.raid.provision.ProvisionDrive
import io.nexora.mock.raid.provision.ProvisionJob
import io.nexora.mock.raid.provision.ProvisionPlan
import io.nexora.mock.raid.provision.ProvisionState
import io.nexora.mock.raid.provision.validProvisionDriveCount
import io.nexora.mock.raid.provision.validProvisionName

private val raidProfiles = listOf("raid0", "raid1", "raid10")
private val profileLabels = mapOf("single" to "Single drive", "raid0" to "RAID 0", "raid1" to "RAID 1", "raid10" to "RAID 10")
private const val RAID0_WARNING = "RAID 0 has no redundancy. One drive failure can destroy the array."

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
internal fun ProvisionDriveAction(drive: ProvisionDrive, onInitialize: (() -> Unit)?, onWipe: (() -> Unit)?) {
    if (!drive.eligible) {
        MetricLabel(drive.reasons.joinToString(" · ").ifBlank { "This drive is in use." })
    } else {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MotionTextButton(onClick = { onInitialize?.invoke() }, enabled = onInitialize != null) {
                Text("Initialize drive")
            }
            if (drive.canWipe && onWipe != null) MotionTextButton(onClick = onWipe) {
                Text("Wipe drive")
            }
        }
    }
}

@Composable
internal fun WipeDriveDialog(
    drive: ProvisionDrive?, canAuthorize: Boolean, onDismiss: () -> Unit,
    onAuthorize: (ProvisionDrive, String) -> Unit,
) {
    var confirmation by remember(drive?.revision) { mutableStateOf("") }
    NexoraDialog(
        onDismissRequest = onDismiss,
        title = { Text("Wipe drive") },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (drive == null) {
                    Text("The drive review changed. Close this dialog and select the drive again.")
                } else {
                    ProvisionDriveSummary(drive)
                    Text("This removes the partition table and filesystem signatures. Existing files will become inaccessible.",
                        color = MaterialTheme.colorScheme.error)
                    ProvisionTextField("Type ${drive.device} to confirm", confirmation, { confirmation = it }, 64)
                }
            }
        },
        confirmButton = {
            PrimaryButton(
                enabled = canAuthorize && drive?.canWipe == true && confirmation == drive.device,
                onClick = { drive?.let { onAuthorize(it, confirmation) } },
            ) { Text("Authorize wipe") }
        },
        dismissButton = { MotionTextButton(onClick = onDismiss) { Text("Cancel") } },
    )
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
    "verify", "verifying" -> "Verifying storage"
    "complete", "completed" -> "Provisioning finished"
    else -> null
}

private fun deletionStageLabel(stage: String) = when (stage) {
    "validation" -> "Validating the reviewed storage"
    "queue" -> "Registering server job"
    "schedules" -> "Disabling associated schedules"
    "fstab_backup" -> "Backing up the mount configuration"
    "unmount" -> "Unmounting storage"
    "fstab" -> "Removing the persistent mount"
    "snapper" -> "Retiring local snapshot configuration"
    "signatures" -> "Removing filesystem signatures"
    "refresh" -> "Refreshing device inventory"
    "verification" -> "Verifying released drives"
    "complete" -> "Storage operation finished"
    else -> stage.replace('_', ' ').replaceFirstChar { it.uppercase() }
}

@Composable
internal fun ProvisionJobCard(
    job: ProvisionJob, fresh: Boolean, onOpen: (() -> Unit)? = null, details: Boolean = false,
) {
    val status = when (job.status) {
        "queued" -> "Accepted"
        "running" -> "Running"
        "succeeded" -> if (job.isScrub) "Request applied" else "Completed"
        "failed" -> "Failed"
        "interrupted" -> "Interrupted"
        "partial" -> "Requires review"
        else -> "Unavailable"
    }
    StorageCard(onClick = onOpen) {
        SectionTitle(job.name)
        Field("Status", status)
        if (job.isDeletion || job.isStorageRemoval || job.isWipe) {
            Field("Operation", when {
                job.isWipe -> "Wipe drive"
                job.isStorageRemoval -> "Remove standalone storage"
                else -> "Delete RAID array"
            })
            Field("Stage", deletionStageLabel(job.stage))
            Field("Released drives", job.released.joinToString("\n").ifBlank { "None confirmed" })
        } else if (job.isScrub) {
            Field("Operation", "RAID scrub request")
        } else stageLabel(job.stage)?.let { Field("Stage", it) }
        Field(if (job.isWipe) "Device" else "Mount path", job.target)
        job.fsid?.let { Field("Filesystem UUID", it) }
        job.total?.let { Field("Total capacity", formatBytes(it)) }
        job.available?.let { Field("Available", formatBytes(it)) }
        job.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        if (details) {
            job.dataPath?.let { Field("File access path", it) }
            val completed = when {
                job.isDeletion || job.isStorageRemoval || job.isWipe ->
                    job.completed.map(::deletionStageLabel).distinct()
                job.isScrub -> emptyList()
                else -> job.completed.mapNotNull(::stageLabel).distinct()
            }
            if (completed.isNotEmpty()) Field("Completed stages", completed.joinToString("\n"))
            if ((job.isDeletion || job.isStorageRemoval || job.isWipe) &&
                job.status in setOf("partial", "failed", "interrupted")) {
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
    var erase by rememberSaveable { mutableStateOf(false) }
    var confirmation by rememberSaveable { mutableStateOf("") }

    val eligible = state.drives.filter { it.eligible }
    val chosen = eligible.filter { it.selectionKey() in selected }
    val namePage = if (single) 1 else 2
    val reviewPage = namePage + 1
    val selectable = chosen.size in 1..16 && chosen.size == selected.size
    val profileValid = selectable && validProvisionDriveCount(profile, chosen.size)
    val validName = validProvisionName(name)
    val unavailable = state.unavailableNames.any { it.equals(name, ignoreCase = true) } ||
        telemetry.any { dev ->
            dev.filesystems.any { fs ->
                fs.label.equals(name, ignoreCase = true) ||
                    fs.mounts.any { it.substringAfterLast('/').equals(name, ignoreCase = true) }
            }
        }
    val target = "/Storage/$name"
    val needsErase = chosen.any { it.signatures.isNotEmpty() }
    val live = state.authorizationAvailable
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
        if (!live) MetricLabel("A fresh drive inventory and an idle storage worker are required.")
        key(page) {
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    page == 0 -> {
                        item { SectionTitle(if (single) "Selected drive" else "Select drives") }
                        if (single) {
                            singleDrive?.let {
                                item { StorageCard { DriveSelectionLabel(it) } }
                            }
                        } else {
                            item { MetricLabel("Select one or more eligible drives.") }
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
                                        DriveSelectionLabel(drive, Modifier.weight(1f))
                                    }
                                }
                            }
                        }
                        if (chosen.size != selected.size || single && chosen.isEmpty()) item {
                            Text("A selected drive is no longer eligible. Return to Storage and review the latest inventory.",
                                color = MaterialTheme.colorScheme.error)
                        }
                    }
                    !single && page == 1 -> {
                        item {
                            SectionTitle("Select RAID type")
                            NexoraSegments(raidProfiles.map(profileLabels::getValue), raidProfiles.indexOf(profile),
                                { profile = raidProfiles[it] })
                            MetricLabel(when (profile) {
                                "raid0" -> "RAID 0 requires at least one drive."
                                "raid10" -> "RAID 10 requires at least three drives."
                                else -> "RAID 1 requires at least two drives."
                            })
                            if (chosen.map { it.bytes }.distinct().size > 1) {
                                MetricLabel("Drives of the same capacity are recommended for better space utilization.")
                            }
                            if (profile == "raid0") Text(RAID0_WARNING, color = MaterialTheme.colorScheme.error)
                        }
                        item { CapacityEstimate(profile, chosen) }
                    }
                    page == namePage -> {
                        item { SectionTitle("Name storage") }
                        item { ProvisionTextField("Storage name", name, { name = it }, 64) }
                        if (name.isNotEmpty()) item {
                            when {
                                !validName -> MetricLabel("Start with a letter or number. Use only letters, numbers, underscores or hyphens, and avoid the installer names main and General_Storage.")
                                unavailable -> Text("This storage name is already in use.", color = MaterialTheme.colorScheme.error)
                                else -> Field("Mount location", target)
                            }
                        }
                    }
                    else -> {
                        item {
                            StorageCard {
                                SectionTitle(name)
                                Field("Mount location", target)
                                Field("Storage manager", account)
                            }
                        }
                        item { CapacityEstimate(profile, chosen) }
                        if (profile == "raid0") item {
                            Text(RAID0_WARNING, color = MaterialTheme.colorScheme.error)
                        }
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
                            ProvisionTextField("Type the storage name to confirm", confirmation, { confirmation = it }, 64)
                        }
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            if (page > 0) MotionTextButton(onClick = ::goBack) { Text("Back") }
            PrimaryButton(
                enabled = live && when (page) {
                    0 -> selectable
                    namePage -> profileValid && validName && !unavailable
                    reviewPage -> profileValid && validName && !unavailable && confirmation == name && (!needsErase || erase)
                    else -> profileValid
                },
                onClick = {
                    if (page < reviewPage) {
                        if (!single && page == 0 && chosen.size == 1) profile = "raid0"
                        page++
                    } else onSubmit(ProvisionPlan(
                        profile = profile, name = name, drives = chosen, erase = erase, confirmation = confirmation,
                    ))
                },
            ) { Text(if (page == reviewPage) "Authorize" else if (page == namePage) "Review" else "Continue") }
        }
    }
}

@Composable
private fun DriveSelectionLabel(drive: ProvisionDrive, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(drive.model.ifBlank { drive.device })
        MetricLabel("${drive.device} · ${formatBytes(drive.bytes)}")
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
        "raid0" -> smallest.coerceAtMost(Long.MAX_VALUE / drives.size) * drives.size
        "raid1" -> minOf(raw / 2, rawCapacity(drives.sortedByDescending { it.bytes }.drop(1)))
        "raid10" -> (smallest / 2).coerceAtMost(Long.MAX_VALUE / drives.size) * drives.size
        else -> null
    }
}

@Composable
private fun CapacityEstimate(profile: String, drives: List<ProvisionDrive>) {
    StorageCard {
        Field("Configuration", profileLabels.getValue(profile))
        Field("Selected drives", drives.size.toString())
        Field("Estimated usable before overhead", formatBytes(usableCapacity(profile, drives)))
    }
}

@Composable
private fun ProvisionTextField(title: String, value: String, onValue: (String) -> Unit, limit: Int) {
    OutlinedTextField(
        value, { onValue(it.take(limit)) },
        modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text(title) },
    )
}
