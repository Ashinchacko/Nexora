package io.nexora.mock.raid.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.nexora.mock.driveprotection.ProtectionDrive
import io.nexora.mock.driveprotection.ProtectionIncident
import io.nexora.mock.driveprotection.ProtectionReport
import io.nexora.mock.driveprotection.driveFor
import io.nexora.mock.driveprotection.protectionRisk
import io.nexora.mock.design.*
import io.nexora.mock.StorageDevice
import io.nexora.mock.StorageRaid
import io.nexora.mock.StorageUiState
import io.nexora.mock.monitoring.percent
import io.nexora.mock.raid.provision.ProvisionDrive
import io.nexora.mock.raid.provision.ProvisionArrayHealth
import io.nexora.mock.raid.provision.ProvisionJob
import io.nexora.mock.notifications.ui.ForwardChevron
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
    device: StorageDevice, delete: (() -> Unit)? = null, remove: (() -> Unit)? = null, details: (() -> Unit)?,
    initialize: (() -> Unit)? = null, wipe: (() -> Unit)? = null,
) {
    var opened by remember(device.id) { mutableStateOf(false) }
    Box {
        MotionIconButton(onClick = { opened = true }, enabled =
            details != null || delete != null || remove != null || initialize != null || wipe != null) {
            Icon(painterResource(R.drawable.ic_more), "Actions for ${device.displayName}", Modifier.size(20.dp))
        }
        DropdownMenu(opened, { opened = false }, Modifier.heightIn(max = 420.dp)) {
            details?.let { action -> DropdownMenuItem(text = { Text("Details") }, onClick = { opened = false; action() }) }
            initialize?.let { action ->
                DropdownMenuItem(text = { Text("Initialize drive") }, onClick = { opened = false; action() })
            }
            wipe?.let { action ->
                DropdownMenuItem(text = { Text("Wipe drive", color = MaterialTheme.colorScheme.error) },
                    onClick = { opened = false; action() })
            }
            if (remove != null) {
                HorizontalDivider()
                DropdownMenuItem(text = { Text("Remove standalone storage") },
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

@Composable private fun Capacity(capacity: StorageCapacity) = StorageCard {
    SectionTitle("Capacity")
    capacity.usage?.let { UsageBar(it.fraction) }
    Field("Used", formatBytes(capacity.used))
    Field("Total usable", formatBytes(capacity.total))
    Field("Available", formatBytes(capacity.available))
}

internal val ProvisionJob.inProgress get() = status == "queued" || status == "running"

internal fun ProvisionState.progressJob(): ProvisionJob? {
    val active = jobs.filter { it.inProgress }
    return active.firstOrNull { it.id == trackedJobId } ?: active.firstOrNull()
}

internal fun ProvisionState.finishedJobs() = jobs.filterNot { it.inProgress }

internal fun List<StorageDevice>.physicalDisks() =
    filter { it.raid == null && !it.kind.equals("Logical", true) && !it.isBtrfsPool }

internal fun List<StorageDevice>.detectedArrays() = filter { it.raid != null }

internal fun StorageDevice.arrayWarning(): String? {
    val array = raid ?: return null
    return if ((array.failed ?: 0) > 0 || array.members.any { it.state.equals("missing", true) }) "Degraded"
    else statusLabel.takeIf { it in setOf("Warning", "Degraded", "Failing") }
}

@Composable private fun Overview(device: StorageDevice, temperature: Double?, physicalCapacity: Long? = null) = StorageCard {
    SectionTitle("Overview")
    MetricLabel(device.raid?.level?.storageLabel() ?: device.kind.takeIf(String::isNotBlank)?.storageLabel() ?: "Drive")
    val status = if (device.raid == null) device.statusLabel else device.arrayWarning()
    status?.let { Badge(it, statusTint(it)) }
    physicalCapacity?.let { Field("Physical capacity", formatBytes(it)) }
    Field("Temperature", temperature?.let { "${formatNumber(it)} °C" } ?: "Unavailable")
}

@Composable private fun StorageNavigationRow(label: String, onClick: () -> Unit) {
    MotionTextButton(onClick = onClick, modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
        Text(label, Modifier.weight(1f))
        ForwardChevron()
    }
}

@Composable private fun DriveInformation(device: StorageDevice, devices: List<StorageDevice>) = StorageCard {
    SectionTitle("Drive information")
    val filesystem = device.primaryFilesystem
    filesystem?.type?.takeIf(String::isNotBlank)?.let { Field("Filesystem", it) }
    device.transport.takeIf { it.isNotBlank() && it != "Btrfs" }?.let { Field("Connection", it) }
    Field("Storage role", driveMembership(device, devices))
    Field("Primary mount", filesystem?.mounts?.primaryStorageMount() ?: "Unmounted")
}

private fun driveMembership(device: StorageDevice, devices: List<StorageDevice>): String = when {
    device.raid != null -> "RAID array"
    device.system -> "System drive"
    devices.any { array -> array.raid != null &&
        (device.id in array.childIds || array.raid.members.any { it.deviceId == device.id }) } -> "RAID member"
    device.filesystems.any { it.mounts.isNotEmpty() } -> "In use"
    device.filesystems.isEmpty() -> "Storage drive"
    else -> "Unmounted"
}

@Composable private fun Identifier(label: String, value: String) {
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    var show by rememberSaveable(label, value) { mutableStateOf(false) }
    if (show) {
        Field(label, value)
        MotionTextButton(onClick = { clipboard.setText(androidx.compose.ui.text.AnnotatedString(value)) }) {
            Text("Copy ${label.lowercase()}")
        }
    } else {
        MotionTextButton(onClick = { show = true }) { Text("Show ${label.lowercase()}") }
    }
}

@Composable private fun AdvancedStoragePage(
    device: StorageDevice,
    storage: StorageUiState,
    close: () -> Unit,
    inspect: (String) -> Unit,
    maintenance: (@Composable () -> Unit)?,
) {
    androidx.activity.compose.BackHandler(onBack = close)
    val array = device.raid
    val physical = !device.isBtrfsPool
    val filesystems = device.filesystems.distinctBy { listOf(it.type, it.profile, it.uuid) }
    LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Advanced details", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                MotionTextButton(onClick = close) { Text("Back") }
            }
        }
        if (physical) item {
            StorageCard {
                SectionTitle("Device information")
                device.model.takeIf(String::isNotBlank)?.let { Field("Model", it) }
                device.vendor.takeIf(String::isNotBlank)?.let { Field("Manufacturer", it) }
                device.name.takeIf(String::isNotBlank)?.let { Field("Device path", device.identifier) }
                device.transport.takeIf(String::isNotBlank)?.let { Field("Connection", it) }
                device.serial.takeIf(String::isNotBlank)?.let { Identifier("Serial number", it) }
            }
        }
        if (device.partitions.isNotEmpty()) {
            item { SectionTitle("Partitions") }
            items(device.partitions, key = { it.name }) { part ->
                StorageCard {
                    Text(part.name, style = MaterialTheme.typography.titleSmall)
                    val information = listOfNotNull(part.type.takeIf(String::isNotBlank),
                        part.capacityBytes?.let { formatBytes(it) }, part.mounts.primaryStorageMount())
                    if (information.isNotEmpty()) MetricLabel(information.joinToString(" · "))
                }
            }
        }
        if (filesystems.isNotEmpty() || array != null) item {
            StorageCard {
                SectionTitle("Filesystem")
                val types = filesystems.map { it.type }.filter(String::isNotBlank).distinct()
                if (types.isNotEmpty()) Field("Type", types.joinToString())
                array?.level?.takeIf(String::isNotBlank)?.let { Field("RAID profile", it.storageLabel()) }
                val uuids = filesystems.map { it.uuid }.filter(String::isNotBlank).distinct()
                (device.primaryFilesystem?.uuid?.takeIf(String::isNotBlank) ?: uuids.singleOrNull())
                    ?.let { Identifier("Filesystem identifier", it) }
            }
        }
        item {
            StorageCard {
                SectionTitle("Drive health")
                Field(if (array == null) "SMART status" else "Status", device.statusLabel)
                when (device.health?.reason) {
                    "sleeping" -> MetricLabel("The drive is asleep. Readings refresh when it wakes.")
                    "permission_denied" -> MetricLabel("The server could not read drive health.")
                    "collection_failed" -> MetricLabel("The latest drive health check failed.")
                }
                device.health?.temperatureC?.let { Field("Temperature", "${formatNumber(it)} °C") }
                device.health?.powerOnHours?.let { Field("Power-on hours", it.toString()) }
                device.health?.wearPercent?.let { Field("Wear", percent(it)) }
                device.health?.warning?.takeIf(String::isNotBlank)?.let { warning ->
                    Field("Detected warning", if (warning.startsWith("NVMe critical warning"))
                        "The drive reported a critical warning" else warning)
                }
                array?.failed?.takeIf { it > 0 }?.let { Field("Failed or missing drives", it.toString()) }
                array?.let { SyncProgress(it) }
            }
        }
        if (array != null && array.members.isNotEmpty()) {
            item { SectionTitle("Member drives") }
            items(array.members.sortedBy { it.slot ?: Int.MAX_VALUE }) { member ->
                val drive = storage.devices.find { it.id == member.deviceId && !member.state.equals("missing", true) }
                val name = drive?.displayName ?: member.name.ifBlank { "Drive unavailable" }
                StorageCard(onClick = drive?.let { { inspect(it.id) } }) {
                    Text(name, style = MaterialTheme.typography.titleSmall)
                    Field("Status", member.state.storageLabel())
                    member.capacityBytes?.let { Field("Capacity", formatBytes(it)) }
                }
            }
        }
        if (maintenance != null) item { maintenance() }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun RaidStorageScreen(
    storage: StorageUiState, modifier: Modifier, selectedId: String?,
    onInspect: (String) -> Unit, onPerformance: (String?) -> Unit,
    provision: ProvisionState = ProvisionState(),
    provisionAccount: String? = null,
    refreshProvision: () -> Unit = {},
    refreshing: Boolean = false,
    onRefresh: () -> Unit = {},
    submitProvision: (ProvisionPlan) -> Boolean = { false },
    requestScrub: (ProvisionArrayHealth, Boolean) -> Unit = { _, _ -> },
    requestDeletion: (RaidDeletionReview, String, Boolean) -> Boolean = { _, _, _ -> false },
    requestWipe: (ProvisionDrive, String) -> Boolean = { _, _ -> false },
    protection: ProtectionReport? = null,
    onOpenProtection: () -> Unit = {},
    onProtectionIncident: (String) -> Unit = {},
) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var wizard by rememberSaveable { mutableStateOf<String?>(null) }
    var wipingDrive by rememberSaveable { mutableStateOf<String?>(null) }
    var inspectingJob by rememberSaveable { mutableStateOf<String?>(null) }
    var deletingArray by rememberSaveable { mutableStateOf<String?>(null) }
    var removingStandalone by rememberSaveable { mutableStateOf<String?>(null) }
    val selected = storage.devices.find { it.id == selectedId }
    val array = selected?.raid
    val selectedProtection = selected?.let { protection?.driveFor(it) }
    val selectedIncident = selectedProtection?.let { evidence ->
        protection?.incidents?.filter { it.active && it.device == evidence.id }
            ?.maxWithOrNull(compareBy<ProtectionIncident> { protectionPriority(it.risk) }.thenBy { it.firstSeen })
    }
    var advanced by rememberSaveable(selectedId) { mutableStateOf(false) }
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
        val review = provision.deletionReviews.singleOrNull {
            it.uuid == uuid && (it.standalone == standalone || it.profile.isBlank())
        }
        fun closeReview() {
            removingStandalone = null
            deletingArray = null
        }
        RaidDeletionDialog(review, canProvision, provision.loading, provision.error, standalone,
            onRefresh = refreshProvision, onDismiss = ::closeReview,
            onAuthorize = { reviewed, name, confirmed ->
                if (requestDeletion(reviewed, name, confirmed)) closeReview()
            })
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
            if (jobDetails.inProgress && provision.fresh) item {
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
            selectedId != null && storage.loading && storage.devices.isEmpty() -> LinearProgressIndicator(Modifier.fillMaxWidth())
            selectedId != null && storage.error != null && storage.devices.isEmpty() -> Text(storage.error, Modifier.padding(16.dp))
            selected != null && array != null -> ArrayDetail(
                storage, selected, onInspect, onPerformance, advanced, { advanced = it },
                health = provision.arrays.singleOrNull { it.uuid.equals(array.uuid, ignoreCase = true) },
                provisioningFresh = provision.fresh, canRequestScrub = canProvision, onScrub = requestScrub, onRefresh = refreshProvision,
            )
            selected != null -> DriveDetail(
                storage, selected, onInspect, onPerformance, advanced, { advanced = it },
                provision.matchingDrive(selected),
                if (canProvision) ({ drive -> wizard = drive.id }) else null, onWipe, removeAction(selected),
                selectedProtection, selectedIncident, onProtectionIncident,
            )
            selectedId != null -> Text("Storage item unavailable", Modifier.padding(16.dp))
            else -> {
                NexoraSegments(
                    listOf("Physical Drives", "RAID Arrays"), tab, { tab = it },
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.End) {
                    MotionTextButton(onClick = onOpenProtection) { Text("Drive Protection") }
                }
                val arrays = storage.devices.detectedArrays()
                val drives = storage.devices.physicalDisks()
                val waiting = provision.drives.filter { drive ->
                    drive.eligible && drives.none { provision.matchingDrive(it)?.id == drive.id }
                }
                PullToRefreshBox(isRefreshing = refreshing, onRefresh = onRefresh, modifier = Modifier.weight(1f)) {
                    MotionDestination(tab, direction = if (tab == 0) -1 else 1, modifier = Modifier.fillMaxSize()) {
                        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            item {
                                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                                    Column(Modifier.weight(1f)) {
                                        SectionTitle(if (tab == 0) "Drives" else "RAID Arrays")
                                        if (tab == 0) {
                                            val count = drives.size + waiting.size
                                            MetricLabel("$count ${if (count == 1) "drive" else "drives"}")
                                        }
                                    }
                                    if (tab == 1 && account != null) {
                                        PrimaryButton(onClick = { wizard = "raid" }, enabled = canProvision && eligible.isNotEmpty()) {
                                            Text("Create RAID")
                                        }
                                    }
                                }
                            }
                            if (!refreshing && storage.loading && storage.devices.isEmpty()) item {
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                            }
                            if (storage.error != null && storage.devices.isEmpty()) item { MetricLabel(storage.error) }
                            provision.error?.let { issue -> item { MetricLabel(issue) } }
                            provision.progressJob()?.let { job ->
                                item(key = "provision-${job.id}") {
                                    ProvisionJobCard(job, provision.fresh, onOpen = { inspectingJob = job.id })
                                }
                            }
                            if (tab == 0) {
                                items(drives, key = { "drive-${it.id}" }) { d ->
                                    DriveCard(d, d.cardPresentation(storage.devices), { onInspect(d.id) },
                                        Modifier.animateItem(placementSpec = NexoraMotion.placement), removeAction(d),
                                        protection = protection?.driveFor(d))
                                    provision.matchingDrive(d)?.let { drive ->
                                        ProvisionDriveAction(drive, if (canProvision) ({ wizard = drive.id }) else null,
                                            onWipe?.let { callback -> { callback(drive) } })
                                    }
                                }
                                items(waiting, key = { "provision-drive-${it.id}" }) { drive ->
                                    val reported = StorageDevice(id = drive.id, model = drive.model.ifBlank { "Drive" },
                                        capacityBytes = drive.bytes)
                                    DriveCard(reported, reported.cardPresentation(emptyList()), click = null,
                                        initialize = if (canProvision) ({ wizard = drive.id }) else null,
                                        wipe = onWipe?.takeIf { drive.canWipe }?.let { callback -> { callback(drive) } })
                                }
                                if (drives.isEmpty() && waiting.isEmpty() && !storage.loading && storage.error == null) {
                                    item { MetricLabel("No storage devices") }
                                }
                            } else {
                                items(arrays, key = { "array-${it.id}" }) { array ->
                                    val info = requireNotNull(array.raid)
                                    val deletion: (() -> Unit)? =
                                        if (info.level.lowercase() in setOf("btrfs raid 0", "btrfs raid 1", "btrfs raid 10")) {
                                            { deletingArray = info.uuid; refreshProvision() }
                                        } else null
                                    val memberIds = info.members.map { it.deviceId }.toSet() + array.childIds
                                    val memberWarning = storage.devices.asSequence().filter { it.id in memberIds }
                                        .mapNotNull { protection?.driveFor(it) }
                                        .filter { protectionPriority(it.risk) > 0 }
                                        .maxByOrNull { protectionPriority(it.risk) }
                                    val counters = provision.arrays.singleOrNull {
                                        provision.fresh && it.uuid.equals(info.uuid, ignoreCase = true)
                                    }?.deviceErrors
                                    val warning = memberWarning?.let { it.model + " · " + protectionRisk(it.risk) }
                                        ?: "Drive errors reported".takeIf { counters?.values?.any { it > 0 } == true }
                                    ArrayCard(array, array.presentationName(storage.devices), { onInspect(array.id) },
                                        Modifier.animateItem(placementSpec = NexoraMotion.placement), deletion, warning)
                                }
                                if (arrays.isEmpty() && !storage.loading && storage.error == null) item { MetricLabel("No RAID arrays") }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun protectionPriority(risk: String): Int = when (risk.lowercase()) {
    "high" -> 3
    "medium" -> 2
    "low" -> 1
    else -> 0
}

@Composable private fun DriveCard(
    device: StorageDevice, presentation: DriveCardPresentation, click: (() -> Unit)?,
    modifier: Modifier = Modifier, remove: (() -> Unit)? = null,
    initialize: (() -> Unit)? = null, wipe: (() -> Unit)? = null,
    protection: ProtectionDrive? = null,
) = StorageCard(click, modifier) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        StorageIcon()
        Column(Modifier.weight(1f)) {
            Text(presentation.model, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            val description = listOfNotNull(device.kind.ifBlank { "Type unavailable" }, presentation.location)
            MetricLabel(description.joinToString(" · "))
        }
        StorageMenu(device, remove = remove, details = click, initialize = initialize, wipe = wipe)
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            MetricLabel("Capacity")
            Text(formatBytes(presentation.capacityBytes), style = MaterialTheme.typography.titleLarge)
        }
        ThermometerIcon()
        val temperature = protection?.temperature ?: presentation.temperatureC
        if (temperature != null) Text("${formatNumber(temperature)} °C", style = MaterialTheme.typography.titleLarge)
        else MetricLabel("Unavailable")
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        val health = protection?.let { protectionRisk(it.risk) } ?: device.statusLabel
        val tint = when (health) {
            "High risk" -> MaterialTheme.colorScheme.error
            "Low risk", "Medium risk" -> attentionColor()
            else -> statusTint(health)
        }
        Badge(health, tint)
        presentation.memberships.takeIf { it.isNotEmpty() }?.let { MetricLabel(it.joinToString("\n")) }
    }
    presentation.independentUsage?.let { usage ->
        UsageBar(usage.fraction)
        MetricLabel("${formatBytes(usage.used)} used of ${formatBytes(usage.total)}")
    }
}

@Composable private fun ThermometerIcon() {
    val tint = MaterialTheme.colorScheme.onSurfaceVariant
    val shape = remember {
        PathParser().parsePathString("M9 14V5a3 3 0 0 1 6 0v9a5 5 0 1 1-6 0Z M12 8v9").toPath()
    }
    Canvas(Modifier.size(20.dp)) {
        withTransform({ scale(size.width / 24f, size.height / 24f, pivot = androidx.compose.ui.geometry.Offset.Zero) }) {
            drawPath(shape, tint, style = Stroke(1.6f, cap = StrokeCap.Round))
        }
    }
}

@Composable private fun ArrayCard(
    device: StorageDevice, name: String, click: () -> Unit, modifier: Modifier,
    delete: (() -> Unit)?, protectionWarning: String?,
) = StorageCard(click, modifier) {
    val array = requireNotNull(device.raid)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        StorageIcon()
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            val count = array.configured ?: array.members.size.takeIf { it > 0 }
            MetricLabel(listOfNotNull(array.level.takeIf(String::isNotBlank)?.storageLabel(),
                count?.let { "$it ${if (it == 1) "drive" else "drives"}" }).joinToString(" · "))
        }
        StorageMenu(device, delete = delete, details = click)
    }
    device.arrayWarning()?.let { Badge(it, statusTint(it)) }
    protectionWarning?.let { Badge(it, attentionColor()) }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    val usage = device.cardUsage()
    if (usage != null) {
        Text("${formatBytes(usage.used)} / ${formatBytes(usage.total)}", style = MaterialTheme.typography.titleLarge)
        MetricLabel("Used / total usable")
        UsageBar(usage.fraction)
        usage.available?.let { MetricLabel("${formatBytes(it)} available") }
    } else {
        (device.fsTotal ?: device.capacityBytes)?.let { Field("Total usable", formatBytes(it)) }
        MetricLabel("Usage unavailable")
    }
}

@Composable internal fun StorageLogsScreen(provision: ProvisionState, modifier: Modifier) {
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    androidx.activity.compose.BackHandler(enabled = selectedId != null) { selectedId = null }
    val history = provision.finishedJobs()
    val selected = history.firstOrNull { it.id == selectedId }
    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (selected != null) {
            item { StorageNavigationRow("All storage operations") { selectedId = null } }
            item { ProvisionJobCard(selected, provision.fresh, details = true) }
        } else {
            if (provision.loading && history.isEmpty()) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            else if (history.isEmpty()) item { MetricLabel(provision.error ?: "No completed storage operations") }
            items(history, key = { it.id }) { job ->
                ProvisionJobCard(job, provision.fresh, onOpen = { selectedId = job.id })
            }
        }
    }
}

@Composable private fun DriveDetail(
    storage: StorageUiState, d: StorageDevice, inspect: (String) -> Unit, onPerformance: (String?) -> Unit,
    advanced: Boolean, onAdvanced: (Boolean) -> Unit,
    provisioningDrive: ProvisionDrive?, onInitialize: ((ProvisionDrive) -> Unit)?,
    onWipe: ((ProvisionDrive) -> Unit)?,
    onRemoveStorage: (() -> Unit)?,
    protection: ProtectionDrive?, incident: ProtectionIncident?, onProtectionIncident: (String) -> Unit,
) {
    ObservePerformance(d.id.takeUnless { advanced }, onPerformance)
    if (advanced) {
        val protectionDetails: (@Composable () -> Unit)? = if (protection != null) {
            {
                StorageCard {
                    SectionTitle("Drive Protection")
                    Field("Risk", protectionRisk(protection.risk))
                    if (protection.storage.isNotEmpty()) Field("Affected storage", protection.storage.joinToString())
                    incident?.detail?.takeIf(String::isNotBlank)?.let { MetricLabel(it) }
                    if (incident?.acknowledged == true) MetricLabel("Warning ignored")
                }
            }
        } else null
        AdvancedStoragePage(d, storage, { onAdvanced(false) }, inspect, protectionDetails)
        return
    }
    LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
        val drive = d.cardPresentation(storage.devices)
        item { Text(d.presentationName(storage.devices), style = MaterialTheme.typography.titleLarge) }
        item { Overview(d, protection?.temperature ?: drive.temperatureC, drive.capacityBytes.takeIf { drive.memberships.isNotEmpty() }) }
        if (incident != null) item {
            StorageCard {
                MetricLabel(if (incident.acknowledged) "Warning ignored" else protectionRisk(incident.risk))
                MotionTextButton(onClick = { onProtectionIncident(incident.id) }) { Text("View drive warning") }
            }
        }
        drive.independentCapacity?.let { capacity -> item { Capacity(capacity) } }
        item { IoHistory(storage, d) }
        item { DriveInformation(d, storage.devices) }
        if (onRemoveStorage != null) item {
            MotionTextButton(onClick = onRemoveStorage) { Text("Remove standalone storage") }
        }
        if (provisioningDrive?.eligible == true && (onInitialize != null || provisioningDrive.canWipe && onWipe != null)) item {
            StorageCard {
                ProvisionDriveAction(
                    provisioningDrive,
                    onInitialize?.let { callback -> { callback(provisioningDrive) } },
                    onWipe?.let { callback -> { callback(provisioningDrive) } },
                )
            }
        }
        item { StorageNavigationRow("Advanced details") { onAdvanced(true) } }
    }
}

@Composable private fun SyncProgress(array: StorageRaid) {
    if (array.syncAction.isBlank() || array.syncAction in listOf("idle", "none")) return
    Field(array.syncAction.storageLabel(), percent(array.progressPercent))
    array.progressPercent?.let { UsageBar((it / 100.0).toFloat().coerceIn(0f, 1f)) }
}

@Composable private fun ArrayDetail(
    storage: StorageUiState, device: StorageDevice, inspect: (String) -> Unit,
    onPerformance: (String?) -> Unit, advanced: Boolean, onAdvanced: (Boolean) -> Unit,
    health: ProvisionArrayHealth?, provisioningFresh: Boolean, canRequestScrub: Boolean,
    onScrub: (ProvisionArrayHealth, Boolean) -> Unit, onRefresh: () -> Unit,
) {
    var preferred by rememberSaveable(device.id) { mutableStateOf<String?>(null) }
    var confirmScrub by remember(device.id) { mutableStateOf<Boolean?>(null) }
    val members = device.members(storage.devices)
    val selected = members.find { it.id == preferred } ?: members.firstOrNull()
    val ioDevice = selected ?: device.takeUnless { it.isBtrfsPool }
    ObservePerformance(ioDevice?.id.takeUnless { advanced }, onPerformance)
    if (advanced) {
        val maintenance: (@Composable () -> Unit)? = if (device.isBtrfsPool) {
            {
                StorageCard {
                    SectionTitle("Scrub")
                    if (health == null) MetricLabel("No verified scrub report is available.")
                    else {
                        Field("Status", health.status?.storageLabel() ?: "No recorded result")
                        health.progress?.let { Field("Progress", "$it%") }
                        health.errorSummary?.let { Field("Result", it) }
                        health.deviceErrors.filterValues { it > 0 }.forEach { (counter, total) ->
                            Field(counter.removeSuffix("_errs").storageLabel(), total.toString())
                        }
                        if (!provisioningFresh) MetricLabel("Last known scrub status")
                        val running = health.status == "running"
                        MotionOutlinedButton(onClick = { confirmScrub = running }, enabled = canRequestScrub) {
                            Text(if (running) "Cancel scrub" else "Start scrub")
                        }
                    }
                    MotionTextButton(onClick = onRefresh) { Text("Refresh health") }
                }
            }
        } else null
        AdvancedStoragePage(device, storage, { onAdvanced(false) }, inspect, maintenance)
    } else {
        LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            item { Text(device.presentationName(storage.devices), style = MaterialTheme.typography.titleLarge) }
            item { Overview(device, members.mapNotNull { it.health?.temperatureC }.maxOrNull()) }
            val measured = device.filesystemCapacity()
            val capacity = measured?.copy(total = measured.total ?: device.capacityBytes)
                ?: device.capacityBytes?.let { StorageCapacity(used = null, total = it, available = null) }
            capacity?.let { item { Capacity(it) } }
            item { IoHistory(storage, ioDevice, members.takeIf { it.isNotEmpty() }) { preferred = it } }
            item { DriveInformation(device, storage.devices) }
            item { StorageNavigationRow("Advanced details") { onAdvanced(true) } }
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
