package io.nexora.mock.raid.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.*
import io.nexora.mock.StorageDevice
import io.nexora.mock.StorageRaid
import io.nexora.mock.StorageUiState
import io.nexora.mock.monitoring.percent
import io.nexora.mock.raid.provision.ProvisionDrive
import io.nexora.mock.raid.provision.ProvisionArrayHealth
import io.nexora.mock.raid.provision.ProvisionJob
import io.nexora.mock.raid.provision.ProvisionPlan
import io.nexora.mock.raid.provision.ProvisionState
import io.nexora.mock.raid.provision.RaidDeletionReview
import io.nexora.mock.home.DashGlyph
import io.nexora.mock.home.DashIcon
import androidx.compose.ui.res.painterResource
import io.nexora.mock.R

@Composable internal fun StorageCard(onClick: (() -> Unit)? = null, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val body: @Composable ColumnScope.() -> Unit = {
        Column(Modifier.padding(horizontal = 13.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp), content = content)
    }
    if (onClick == null) ShadedCard(modifier.fillMaxWidth(), content = body)
    else ShadedCard(onClick = onClick, modifier = modifier.fillMaxWidth(), content = body)
}
@Composable internal fun Badge(label: String, color: Color = MaterialTheme.colorScheme.primary) {
    Surface(shape = RoundedCornerShape(8.dp), color = color.copy(alpha = .12f)) { Text(label, Modifier.padding(horizontal = 7.dp, vertical = 2.dp), style = MaterialTheme.typography.labelSmall, color = color) }
}
@Composable private fun statusTint(label: String) = when (label) { "Healthy", "Active", "Completed" -> MaterialTheme.colorScheme.primary; "Failed", "Failing", "Faulty", "Missing" -> MaterialTheme.colorScheme.error; "Warning", "Degraded", "Rebuilding", "Resyncing", "Checking", "Unknown" -> attentionColor(); else -> MaterialTheme.colorScheme.onSurfaceVariant }
@Composable internal fun Field(label: String, value: String) { Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) { Text(label, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall); Text(value, modifier = Modifier.weight(1.5f, fill = false), style = MaterialTheme.typography.bodySmall) } }
@Composable private fun StorageIcon() {
    Box(Modifier.size(36.dp).shadedSurface(RoundedCornerShape(10.dp), elevated = true), contentAlignment = Alignment.Center) {
        DashIcon(DashGlyph.Storage, MaterialTheme.colorScheme.onSurface, Modifier.size(21.dp))
    }
}

@Composable private fun StorageMenu(
    device: StorageDevice, delete: (() -> Unit)? = null, remove: (() -> Unit)? = null, details: () -> Unit,
) {
    var opened by remember(device.id) { mutableStateOf(false) }
    Box {
        MotionIconButton(onClick = { opened = true }) {
            Icon(painterResource(R.drawable.ic_more), "Actions for ${device.displayName}", Modifier.size(20.dp))
        }
        DropdownMenu(opened, { opened = false }, Modifier.heightIn(max = 420.dp)) {
            DropdownMenuItem(text = { Text("Details") }, onClick = { opened = false; details() })
            if (remove != null) {
                HorizontalDivider()
                DropdownMenuItem(text = { Text("Delete storage") },
                    onClick = { opened = false; remove() })
            }
            if (delete != null) {
                HorizontalDivider()
                DropdownMenuItem(
                    text = { Text("Delete RAID array", color = MaterialTheme.colorScheme.error) },
                    onClick = { opened = false; delete() },
                )
            }
        }
    }
}

@Composable private fun Capacity(device: StorageDevice, details: Boolean = false, raw: Long? = null) {
    val total = device.fsTotal
    val used = device.fsUsed
    if (details) {
        Field("Usable capacity", formatBytes(total ?: device.capacityBytes.takeIf { device.raid != null }))
        if (device.raid != null) Field("Raw physical capacity", formatBytes(raw))
        else if (device.capacityBytes != null && device.capacityBytes != total) {
            Field("Drive capacity", formatBytes(device.capacityBytes))
        }
    }
    Field("Used", formatBytes(used))
    Field("Available", formatBytes(device.fsAvailable))
    if (total != null && total > 0 && used != null) {
        val ratio = (used.toDouble() / total).coerceIn(0.0, 1.0)
        if (details) Field("Utilization", percent(ratio * 100))
        UsageBar(ratio.toFloat())
    }
}

@Composable private fun FilesystemDetails(device: StorageDevice) {
    device.filesystems.forEach { fs ->
        HorizontalDivider()
        Field("Filesystem", fs.type.ifBlank { "Unavailable" })
        if (fs.label.isNotBlank()) Field("Label", fs.label)
        if (fs.profile.isNotBlank()) Field("Profile", fs.profile)
        Field("Mount", fs.mounts.joinToString("\n").ifBlank { "Unmounted" })
        if (device.filesystems.size > 1) {
            Field("Used / total", "${formatBytes(fs.usedBytes)} / ${formatBytes(fs.totalBytes)}")
            Field("Available", formatBytes(fs.availableBytes))
        }
    }
    if (device.filesystems.isEmpty()) Field("Filesystem", "Unavailable")
}

@Composable private fun Overview(
    device: StorageDevice, status: String = device.statusLabel, warmestMember: Double? = null,
) = StorageCard {
    SectionTitle("Overview")
    Text(device.displayName, style = MaterialTheme.typography.titleLarge)
    Field("Type", device.raid?.level?.storageLabel() ?: device.kind.storageLabel())
    Field(if (device.raid == null) "SMART health" else "Health", status)
    val temperature = device.health?.temperatureC ?: warmestMember
    Field(if (device.raid == null) "Temperature" else "Warmest member",
        temperature?.let { "${formatNumber(it)} °C" } ?: "Unavailable")
}

@Composable private fun DriveInformation(device: StorageDevice) = StorageCard {
    SectionTitle("Drive information")
    device.model.takeIf(String::isNotBlank)?.let { Field("Model", it) }
    Field("Filesystem", device.filesystems.map { it.type }.filter(String::isNotBlank).distinct()
        .joinToString().ifBlank { "Unavailable" })
    device.transport.takeIf(String::isNotBlank)?.let { Field("Connection", it) }
    val mounts = device.filesystems.flatMap { it.mounts }.distinct()
    Field("Primary mount", mounts.minWithOrNull(compareBy<String> { it.length }.thenBy { it }) ?: "Unmounted")
    device.raid?.let { Field("RAID configuration", it.level.storageLabel()) }
}

@Composable private fun AdvancedDetails(id: String, content: @Composable ColumnScope.() -> Unit) {
    var expanded by rememberSaveable(id) { mutableStateOf(false) }
    StorageCard {
        MotionTextButton(onClick = { expanded = !expanded }) {
            Text(if (expanded) "Hide advanced details" else "Advanced details")
        }
        if (expanded) content()
    }
}

private fun driveMembership(device: StorageDevice, arrays: List<StorageDevice>): String {
    if (device.system) return "OS drive"
    val names = arrays.filter { array ->
        device.id in array.childIds || array.raid?.members.orEmpty().any { it.deviceId == device.id }
    }.map { it.displayName }.distinct()
    if (names.isNotEmpty()) return names.joinToString(", ", prefix = "Member of ")
    return if (device.filesystems.any { it.mounts.isNotEmpty() }) "Standalone storage" else "Unmounted"
}

@Composable internal fun RaidStorageScreen(
    storage: StorageUiState, modifier: Modifier, selectedId: String?,
    onInspect: (String) -> Unit, onPerformance: (String?) -> Unit,
    provision: ProvisionState = ProvisionState(),
    provisionAccount: String? = null,
    refreshProvision: () -> Unit = {},
    submitProvision: (ProvisionPlan) -> Boolean = { false },
    requestScrub: (ProvisionArrayHealth, Boolean) -> Unit = { _, _ -> },
    onInspectDeletion: (RaidDeletionReview) -> Unit = {},
    onDeleteVerified: (RaidDeletionReview) -> Unit = {},
    onClearDeletionInspection: () -> Unit = {},
    openInFiles: (String) -> Unit = {},
    requestWipe: (ProvisionDrive, String) -> Boolean = { _, _ -> false },
) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var wizard by rememberSaveable { mutableStateOf<String?>(null) }
    var wipingDrive by rememberSaveable { mutableStateOf<String?>(null) }
    var inspectingJob by rememberSaveable { mutableStateOf<String?>(null) }
    var deletingArray by rememberSaveable { mutableStateOf<String?>(null) }
    var removingStandalone by rememberSaveable { mutableStateOf<String?>(null) }
    val selected = storage.devices.find { it.id == selectedId }
    val array = selected?.raid
    val account = provisionAccount
    val canProvision = provision.authorizationAvailable
    val canWipe = canProvision && provision.wipeDrive
    val onWipe: ((ProvisionDrive) -> Unit)? = if (canWipe) {
        { drive -> wipingDrive = "${drive.id}:${drive.revision}" }
    } else null
    wipingDrive?.let { key ->
        val reviewed = provision.drives.singleOrNull { "${it.id}:${it.revision}" == key }
        WipeDriveDialog(reviewed, canWipe, onDismiss = { wipingDrive = null }) { drive, confirmation ->
            if (requestWipe(drive, confirmation)) wipingDrive = null
        }
    }
    val eligible = provision.drives.filter { it.eligible }
    val driveSelection = wizard
    (removingStandalone ?: deletingArray)?.let { uuid ->
        val standalone = removingStandalone != null
        val reported = provision.deletionReviews.singleOrNull {
            it.uuid == uuid && (it.standalone == standalone || it.profile.isBlank())
        }
        val arrayDevice = storage.devices.singleOrNull { it.raid?.uuid.equals(uuid, ignoreCase = true) }
        val profile = if (standalone) "single" else when (arrayDevice?.raid?.level?.lowercase()) {
            "btrfs raid 0" -> "raid0"
            "btrfs raid 1" -> "raid1"
            "btrfs raid 10" -> "raid10"
            else -> ""
        }
        val primary = arrayDevice?.filesystems?.singleOrNull { fs ->
            fs.type == "btrfs" && fs.mounts.any { mount ->
                mount.startsWith("/Storage/") && '/' !in mount.removePrefix("/Storage/")
            }
        }
        val mount = primary?.mounts?.singleOrNull { it.startsWith("/Storage/") && '/' !in it.removePrefix("/Storage/") }
        val preliminary = if (reported != null) reported.copy(profile = reported.profile.ifBlank { profile })
        else if (arrayDevice != null && primary != null && mount != null && profile.isNotBlank()) {
            RaidDeletionReview(uuid.lowercase(), arrayDevice.displayName, profile, mount, primary.mounts,
                emptyList(), primary.totalBytes, primary.usedBytes, null, emptyList(), emptyList(), "")
        } else null
        fun closeReview() {
            removingStandalone = null
            deletingArray = null
            onClearDeletionInspection()
        }
        if (preliminary != null) {
            val verified = provision.verifiedDeletion?.takeIf {
                it.uuid.equals(preliminary.uuid, true) && it.mount == preliminary.mount && it.profile == preliminary.profile
            }
            RaidDeletionDialog(preliminary, verified, provision.inspectingDeletion || provision.authorizing,
                provision.deletionError, canInspect = canProvision && provision.deletionPreflightAvailable,
                onInspect = { onInspectDeletion(preliminary) }, onDismiss = ::closeReview,
                onDelete = {
                    if (verified != null) {
                        onDeleteVerified(verified)
                        removingStandalone = null
                        deletingArray = null
                    }
                },
                onOpenFiles = { openInFiles(preliminary.mount) })
        } else {
            NexoraDialog(
                onDismissRequest = ::closeReview,
                title = { Text("Check storage") },
                text = { Text("The selected volume could not be identified. Refresh storage and try again.") },
                confirmButton = { MotionTextButton(onClick = ::closeReview) { Text("Close") } },
            )
        }
    }
    fun removeAction(device: StorageDevice): (() -> Unit)? {
        if (!provision.removeStandalone) return null
        val mounts = device.filesystems.filter { fs ->
            val profiles = fs.profile.split(", ").filterNot { it.startsWith("system ") }.toSet()
            fs.type == "btrfs" && (profiles == setOf("data single", "metadata dup")
                || profiles == setOf("data single", "metadata single"))
        }.flatMap { it.mounts }
        val review = provision.deletionReviews.singleOrNull {
            it.mount in mounts && (it.standalone || it.profile.isBlank())
        } ?: return null
        return {
            onClearDeletionInspection()
            removingStandalone = review.uuid
            refreshProvision()
        }
    }
    val jobDetails = provision.jobs.firstOrNull { it.id == inspectingJob }
    if (jobDetails != null) {
        androidx.activity.compose.BackHandler { inspectingJob = null }
        LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(when {
                        jobDetails.isDeletion -> "RAID deletion"
                        jobDetails.isStorageRemoval -> "Standalone storage removal"
                        jobDetails.isScrub -> "RAID scrub request"
                        jobDetails.isWipe -> "Drive wipe"
                        else -> "Storage provisioning"
                    },
                        Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    MotionTextButton(onClick = { inspectingJob = null }) { Text("Back") }
                }
            }
            item { ProvisionJobCard(jobDetails, provision.fresh, details = true) }
            item { Field("Operation ID", jobDetails.id) }
            if (jobDetails.status in setOf("queued", "running") && provision.fresh) item {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }
        return
    }
    if (driveSelection != null && account != null) {
        key(driveSelection) {
            LiveStorageProvision(
                provision, storage.devices, account, driveSelection.takeUnless { it == "raid" }, modifier,
                onCancel = { wizard = null },
                onSubmit = { if (submitProvision(it)) wizard = null },
            )
        }
        return
    }
    Column(modifier.fillMaxSize()) {
        val notice = provision.authorizationNotice ?: when {
            provision.authorizing -> "Waiting for administrator authorization…"
            provision.awaitingReceipt -> "Checking the original storage request…"
            provision.loaded && !provision.authBackground -> "Update the server’s storage helper to authorize operations here."
            else -> null
        }
        notice?.let { Text(it, Modifier.padding(horizontal = 16.dp, vertical = 7.dp),
            style = MaterialTheme.typography.bodySmall) }
        if (storage.error != null && storage.at != null) {
            Text("Last reading · ${io.nexora.mock.monitoring.stampLabel.format(storage.at)}",
                Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall)
        }
        when {
            storage.loading && storage.devices.isEmpty() -> LinearProgressIndicator(Modifier.fillMaxWidth())
            storage.error != null && storage.devices.isEmpty() -> Text(storage.error, Modifier.padding(16.dp))
            selected != null && array != null -> ArrayDetail(
                storage, selected, array, onInspect, onPerformance,
                provision.jobs.filter { it.fsid.equals(array.uuid, ignoreCase = true) }, provision.fresh,
                health = provision.arrays.singleOrNull { it.uuid.equals(array.uuid, ignoreCase = true) },
                canRequestScrub = canProvision, onScrub = requestScrub, onRefresh = refreshProvision,
            )
            selected != null -> DriveDetail(
                storage, selected, onPerformance, provision.matchingDrive(selected),
                if (canProvision) ({ drive -> wizard = drive.id }) else null, onWipe, removeAction(selected),
            )
            selectedId != null -> Text("Storage item unavailable", Modifier.padding(16.dp))
            else -> {
                NexoraSegments(
                    listOf("Physical Drives", "RAID Arrays"), tab, { tab = it },
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
                val arrays = storage.devices.filter { it.raid != null }
                val drives = storage.devices.filter { it.raid == null && !it.kind.equals("Logical", true) && !it.isBtrfsPool }
                MotionDestination(tab, direction = if (tab == 0) -1 else 1, modifier = Modifier.weight(1f)) {
                    LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (account != null || provision.error != null) item {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    if (provision.loading) MetricLabel("Refreshing drive eligibility…")
                                    else provision.error?.let { MetricLabel(it) }
                                }
                                MotionTextButton(onClick = refreshProvision, enabled = !provision.loading) {
                                    Text("Refresh")
                                }
                            }
                        }
                        (provision.jobs.firstOrNull { it.id == provision.trackedJobId } ?: provision.jobs.firstOrNull())?.let { job ->
                            item(key = "provision-${job.id}") {
                                ProvisionJobCard(job, provision.fresh, onOpen = { inspectingJob = job.id })
                            }
                        }
                        if (tab == 0) {
                            items(drives, key = { "drive-${it.id}" }) { d ->
                                DriveCard(d, driveMembership(d, arrays), { onInspect(d.id) },
                                    Modifier.animateItem(placementSpec = NexoraMotion.placement), removeAction(d))
                                provision.matchingDrive(d)?.let { drive ->
                                    ProvisionDriveAction(drive, if (canProvision) ({ wizard = drive.id }) else null,
                                        onWipe?.let { callback -> { callback(drive) } })
                                }
                            }
                            val waiting = provision.drives.filter { drive ->
                                drive.eligible && drives.none { provision.matchingDrive(it)?.id == drive.id }
                            }
                            items(waiting, key = { "provision-drive-${it.id}" }) { drive ->
                                StorageCard {
                                    Text(drive.model.ifBlank { "Drive" }, style = MaterialTheme.typography.titleMedium)
                                    MetricLabel(formatBytes(drive.bytes))
                                    ProvisionDriveAction(drive, if (canProvision) ({ wizard = drive.id }) else null,
                                        onWipe?.let { callback -> { callback(drive) } })
                                }
                            }
                            if (drives.isEmpty()) item { MetricLabel("No storage devices") }
                        } else {
                            item {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                    PrimaryButton(onClick = { wizard = "raid" }, enabled = canProvision && eligible.isNotEmpty()) {
                                        Text("Create RAID")
                                    }
                                }
                                if (provision.fresh && eligible.isEmpty()) MetricLabel("No eligible drives are available.")
                            }
                            items(arrays, key = { "array-${it.id}" }) { a ->
                                val arrayInfo = requireNotNull(a.raid)
                                StorageCard(onClick = { onInspect(a.id) }, modifier = Modifier.animateItem(placementSpec = NexoraMotion.placement)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        StorageIcon()
                                        Spacer(Modifier.width(10.dp))
                                        Column(Modifier.weight(1f)) {
                                            Text(a.displayName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                            val count = arrayInfo.configured ?: arrayInfo.members.size.takeIf { it > 0 }
                                            MetricLabel(listOfNotNull(arrayInfo.level.storageLabel(), count?.let {
                                                if (it == 1) "1 drive" else "$it drives"
                                            }).joinToString(" · "))
                                        }
                                        val status = if (provision.fresh && provision.arrays.any {
                                            it.uuid.equals(arrayInfo.uuid, true) && it.status == "running"
                                        }) "Maintenance" else a.statusLabel
                                        Badge(status, statusTint(status))
                                        val deletion = if (arrayInfo.level.lowercase() in setOf("btrfs raid 0", "btrfs raid 1", "btrfs raid 10")) {
                                            { onClearDeletionInspection(); deletingArray = arrayInfo.uuid; refreshProvision() }
                                        } else null
                                        StorageMenu(a, delete = deletion) { onInspect(a.id) }
                                    }
                                    Capacity(a)
                                }
                            }
                            if (arrays.isEmpty()) item { MetricLabel("No RAID arrays") }
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun DriveCard(
    device: StorageDevice, role: String, click: () -> Unit, modifier: Modifier = Modifier, remove: (() -> Unit)? = null,
) =
    StorageCard(click, modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StorageIcon()
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(device.model.ifBlank { device.displayName }, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                MetricLabel("${device.kind.storageLabel()} · ${formatBytes(device.capacityBytes)}")
            }
            StorageMenu(device, remove = remove, details = click)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Badge("SMART · ${device.statusLabel}", statusTint(device.statusLabel))
            Spacer(Modifier.weight(1f))
            device.health?.temperatureC?.let { MetricLabel("${formatNumber(it)} °C") }
        }
        MetricLabel(role)
    }

@Composable private fun DriveDetail(
    storage: StorageUiState, d: StorageDevice, onPerformance: (String?) -> Unit,
    provisioningDrive: ProvisionDrive?, onInitialize: ((ProvisionDrive) -> Unit)?,
    onWipe: ((ProvisionDrive) -> Unit)?,
    onRemoveStorage: (() -> Unit)?,
) {
    ObservePerformance(d.id.takeUnless { d.isBtrfsPool }, onPerformance)
    LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
        item { Overview(d) }
        item { StorageCard { SectionTitle("Capacity"); Capacity(d, details = true) } }
        item { IoHistory(storage, d.takeUnless { it.isBtrfsPool }) }
        item { DriveInformation(d) }
        if (onRemoveStorage != null) item {
            MotionTextButton(onClick = onRemoveStorage) { Text("Delete storage") }
        }
        if (provisioningDrive != null) item {
            StorageCard {
                ProvisionDriveAction(
                    provisioningDrive,
                    onInitialize?.let { callback -> { callback(provisioningDrive) } },
                    onWipe?.let { callback -> { callback(provisioningDrive) } },
                )
            }
        }
        item {
            AdvancedDetails(d.id) {
                Field("Identifier", d.id)
                Field("Device", d.identifier)
                Field("Manufacturer", d.vendor.ifBlank { "Unavailable" })
                Field("Serial", d.serial.ifBlank { "Unavailable" })
                Field("Role", driveMembership(d, storage.devices.filter { it.raid != null }))
                if (d.removable) Field("Removable", "Yes")
                if (d.unallocatedBytes != null) Field("Unallocated", formatBytes(d.unallocatedBytes))
                if (d.childIds.isNotEmpty()) Field("Backing devices", d.childIds.joinToString("\n") { id ->
                    storage.devices.find { it.id == id }?.identifier ?: id
                })
                d.health?.powerOnHours?.let { Field("Power-on hours", it.toString()) }
                d.health?.wearPercent?.let { Field("Wear", percent(it)) }
                d.health?.warning?.takeIf { it.isNotBlank() }?.let { Field("Warning", it) }
                provisioningDrive?.let {
                    Field("Provisioning identifier", it.id)
                    Field("Signatures", it.signatures.joinToString("\n").ifBlank { "None detected" })
                }
                FilesystemDetails(d)
            }
        }
    }
}

@Composable private fun SyncProgress(array: StorageRaid) {
    if (array.syncAction.isBlank() || array.syncAction in listOf("idle", "none")) return
    Field(array.syncAction.storageLabel(), percent(array.progressPercent))
    array.progressPercent?.let { UsageBar((it / 100.0).toFloat().coerceIn(0f, 1f)) }
}

@Composable private fun ArrayDetail(
    storage: StorageUiState, device: StorageDevice, array: StorageRaid, inspect: (String) -> Unit,
    onPerformance: (String?) -> Unit, provisioningJobs: List<ProvisionJob>, provisioningFresh: Boolean,
    health: ProvisionArrayHealth?, canRequestScrub: Boolean,
    onScrub: (ProvisionArrayHealth, Boolean) -> Unit, onRefresh: () -> Unit,
) {
    var preferred by rememberSaveable(device.id) { mutableStateOf<String?>(null) }
    var confirmScrub by remember(device.id) { mutableStateOf<Boolean?>(null) }
    val members = device.members(storage.devices)
    val selected = members.find { it.id == preferred } ?: members.firstOrNull()
    val ioDevice = selected ?: device.takeUnless { it.isBtrfsPool }
    ObservePerformance(ioDevice?.id, onPerformance)
    val status = if (provisioningFresh && health?.status == "running") "Maintenance" else device.statusLabel
    LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
        item { Overview(device, status, members.mapNotNull { it.health?.temperatureC }.maxOrNull()) }
        item {
            StorageCard {
                SectionTitle("Capacity")
                Capacity(device, details = true, raw = device.rawMemberCapacity(storage.devices))
            }
        }
        item { IoHistory(storage, ioDevice, members.takeIf { it.isNotEmpty() }) { preferred = it } }
        item { DriveInformation(device) }
        if (device.isBtrfsPool) item {
            StorageCard {
                SectionTitle("Scrub")
                if (health == null) {
                    MetricLabel("No verified scrub report is available.")
                } else {
                    Field("Status", health.status?.storageLabel() ?: "No recorded result")
                    health.progress?.let { Field("Progress", "$it%") }
                    health.errorSummary?.let { Field("Result", it) }
                    if (!provisioningFresh) MetricLabel("Last known scrub status")
                    val running = health.status == "running"
                    MotionOutlinedButton(onClick = { confirmScrub = running }, enabled = canRequestScrub) {
                        Text(if (running) "Cancel scrub" else "Start scrub")
                    }
                }
                MotionTextButton(onClick = onRefresh) { Text("Refresh health") }
            }
        }
        item {
            AdvancedDetails(device.id) {
                Field("Identifier", device.id)
                Field("Device", device.identifier)
                if (array.uuid.isNotBlank()) Field("UUID", array.uuid)
                Field("Active members", "${array.active ?: "—"} / ${array.configured ?: "—"}")
                array.spares?.let { Field("Spares", it.toString()) }
                array.failed?.let { Field("Failed or missing", it.toString()) }
                Field("Array state", array.state.storageLabel())
                SyncProgress(array)
                if (array.level.equals("raid0", true)) MetricLabel("No redundancy")
                FilesystemDetails(device)
                health?.started?.let { Field("Scrub started", it) }
                health?.deviceErrors?.forEach { (counter, total) ->
                    Field(counter.removeSuffix("_errs").storageLabel(), total.toString())
                }
                if (array.members.isNotEmpty()) SectionTitle("Member drives")
                array.members.sortedBy { it.slot ?: Int.MAX_VALUE }.forEach { member ->
                    val drive = storage.devices.find {
                        it.id == member.deviceId && !member.state.equals("missing", true)
                    }
                    val name = drive?.model?.ifBlank { drive.displayName } ?: member.name.ifBlank { "Drive unavailable" }
                    if (drive != null) {
                        MotionTextButton(onClick = { inspect(drive.id) }) { Text(name) }
                    } else Text(name, style = MaterialTheme.typography.bodyMedium)
                    Field("Status", member.state.storageLabel())
                    member.slot?.let { Field("Slot", it.toString()) }
                    member.capacityBytes?.let { Field("Member capacity", formatBytes(it)) }
                    if (member.name.isNotBlank()) Field("Device", "/dev/${member.name}")
                    drive?.serial?.takeIf(String::isNotBlank)?.let { Field("Serial", it) }
                    drive?.health?.status?.takeIf(String::isNotBlank)?.let { Field("SMART health", it.storageLabel()) }
                }
                provisioningJobs.forEach { ProvisionJobCard(it, provisioningFresh, details = true) }
            }
        }
    }
    val cancel = confirmScrub
    if (cancel != null && health != null) {
        NexoraDialog(
            onDismissRequest = { confirmScrub = null },
            title = { Text(if (cancel) "Cancel scrub?" else "Start scrub?") },
            text = { Text(if (cancel) "Stop the scrub currently running on ${health.target}."
                else "Verify data and metadata on ${health.target} with repair disabled.") },
            confirmButton = {
                MotionTextButton(onClick = {
                    confirmScrub = null
                    onScrub(health, cancel)
                }, enabled = canRequestScrub) { Text("Authorize") }
            },
            dismissButton = { MotionTextButton(onClick = { confirmScrub = null }) { Text("Back") } },
        )
    }
}
