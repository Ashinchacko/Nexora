package io.nexora.mock.raid.ui

import android.content.pm.ApplicationInfo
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
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.nexora.mock.demo.DemoState
import io.nexora.mock.design.*
import io.nexora.mock.home.*
import io.nexora.mock.raid.data.*
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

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
@Composable private fun statusTint(label: String) = when (label) { "Healthy", "Active", "Completed" -> MaterialTheme.colorScheme.primary; "Failed", "Missing" -> MaterialTheme.colorScheme.error; "Degraded", "Rebuilding", "Resyncing", "Checking", "Unknown" -> attentionColor(); else -> MaterialTheme.colorScheme.onSurfaceVariant }
@Composable internal fun Field(label: String, value: String) { Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) { Text(label, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall); Text(value, style = MaterialTheme.typography.bodySmall) } }
@Composable private fun StorageIcon() {
    Box(Modifier.size(36.dp).shadedSurface(RoundedCornerShape(10.dp), elevated = true), contentAlignment = Alignment.Center) {
        DashIcon(DashGlyph.Storage, MaterialTheme.colorScheme.onSurface, Modifier.size(21.dp))
    }
}
@Composable private fun JobCard(job: RaidJob) = StorageCard {
    Row { Text(job.kind.name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall); Badge("${job.progressPercent}%") }
    UsageBar(job.progressPercent / 100f); Field("Processed", "${bytes(job.completedBytes)} / ${bytes(job.totalBytes)}")
    if (job.status == RaidJobStatus.Running) Field("Speed · remaining", "${bytes(job.rateBytesPerSecond)}/s · ${job.etaSeconds?.let { "${it}s" } ?: "Unavailable"}") else Field("Result", job.status.name)
}
@Composable private fun Stats(state: RaidState) {
    val statuses = state.arrays.map { state.status(it) }
    val counts = listOf("Arrays" to statuses.size, "Healthy" to statuses.count { it == RaidArrayStatus.Healthy }, "Degraded" to statuses.count { it == RaidArrayStatus.Degraded }, "Available" to state.drives.count { !it.system && it.connected && it.health == RaidDriveHealth.Healthy && it.filesystem == RaidFilesystem.Unformatted && state.owner(it.id) == null && state.activeJob(it.id) == null && RaidRules.blockers(state, setOf(it.id)).isEmpty() })
    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        counts.forEach { (label, count) ->
            ShadedCard(Modifier.weight(1f), shape = RoundedCornerShape(10.dp)) {
                Column(Modifier.fillMaxWidth().padding(vertical = 7.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(count.toString(), style = MaterialTheme.typography.titleLarge)
                    Text(label, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}
@Composable private fun Capacity(space: Space, detail: Boolean = false) {
    if (space.used != null) { Field(if (space.usedComplete) "Used" else "Known used", "${bytes(space.used)} / ${bytes(space.total)}"); UsageBar((space.used.toDouble() / space.total).toFloat()) }
    else if (!detail) { Field("Allocated", "${bytes(space.total - space.unallocated)} / ${bytes(space.total)}"); UsageBar(((space.total - space.unallocated).toDouble() / space.total).toFloat()) }
    if (detail) {
        if (space.used == null) Field("Used", "Not measured")
        Field(if (space.availableComplete) "Filesystem available" else "Known available", bytes(space.available)); Field("Unallocated", bytes(space.unallocated)); Field("Unmeasured / reserved", bytes(space.unmeasured))
    }
}

/** The shell owns profile persistence, ticks, and stable-ID drilldown routes. */
@Composable internal fun RaidStorageScreen(repo: RaidRepository, host: DemoState, modifier: Modifier = Modifier, selectedId: String? = null,
    onInspect: (String) -> Unit, onDeleted: () -> Unit) {
    val s by repo.state.collectAsStateWithLifecycle(); val dev = LocalContext.current.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    var tab by rememberSaveable { mutableIntStateOf(0) }; var creating by rememberSaveable { mutableStateOf(false) }
    var review by remember(repo, selectedId) { mutableStateOf<OperationReview?>(null) }; var result by remember(selectedId) { mutableStateOf("") }
    val online = host.powerState == "Running"
    val haptic = rememberNexoraHaptics()
    val enteringWizard = creating && selectedId == null
    MotionDestination(enteringWizard, direction = if (enteringWizard) 1 else -1, modifier = modifier) {
        val offer: (RaidOperation) -> Unit = { op -> val p = repo.preview(op); if (!p.allowed) result = p.blockers.joinToString("; ") else review = OperationReview(op, p, s) }
        val drive = selectedId?.let(s::drive); val array = selectedId?.let(s::array)
        if (enteringWizard) {
            CreateRaidWizard(repo, s, online, Modifier.fillMaxSize(), onCancel = { creating = false }, onCreated = { id -> creating = false; tab = 1; onInspect(id) })
        } else Column(Modifier.fillMaxSize()) {
            if (result.isNotEmpty()) ShadedCard(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) { Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) { Text(result, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall); MotionTextButton(onClick = { result = "" }) { Text("Dismiss") } } }
            if (!online) Text("Host offline", Modifier.padding(horizontal = 16.dp), color = attentionColor())
            if (s.persistenceWarning != null) Text(s.persistenceWarning.orEmpty(), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
            when {
                drive != null -> DriveDetail(s, host, drive, repo, dev, online, offer)
                array != null -> ArrayDetail(s, host, array, repo, online, onInspect, offer)
                selectedId != null -> Text("Storage item no longer exists", Modifier.padding(16.dp))
                else -> {
                    NexoraSegments(
                        listOf("Physical Drives", "RAID Arrays"), tab, { tab = it },
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                    MotionDestination(tab, direction = if (tab == 0) -1 else 1, modifier = Modifier.weight(1f)) {
                        LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (tab == 0) {
                                items(s.drives, key = { "drive-${it.id}" }) { d ->
                                    DriveCard(s, host, d, { onInspect(d.id) }, Modifier.animateItem(placementSpec = NexoraMotion.placement)) {
                                        ActionMenu(d.model, online, details = { onInspect(d.id) }, choices = { driveChoices(repo, d, dev) }, choose = offer)
                                    }
                                }
                            } else {
                                item { Stats(s) }
                                item {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text("RAID Arrays", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                                        PrimaryButton(onClick = { creating = true }, enabled = online && s.persistenceWarning == null) {
                                            Text("+ Create RAID")
                                        }
                                    }
                                }
                                items(s.arrays, key = { "array-${it.id}" }) { a ->
                                    StorageCard(onClick = { onInspect(a.id) }, modifier = Modifier.animateItem(placementSpec = NexoraMotion.placement)) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            StorageIcon()
                                            Spacer(Modifier.width(10.dp))
                                            Column(Modifier.weight(1f)) {
                                                Text(a.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                                MetricLabel("${a.discoveredLevel ?: a.level.label()} · ${a.members.size} drives")
                                            }
                                            val status = s.status(a).name
                                            Badge(status, statusTint(status))
                                            ActionMenu(a.name, online, details = { onInspect(a.id) }, choices = { arrayChoices(repo, s, a) }, choose = offer)
                                        }
                                        val space = raidArraySpace(a)
                                        if (space?.used != null) Capacity(space) else Field("Usable", bytes(a.usable()))
                                        s.activeJob(a.id)?.let { job ->
                                            key(job.id) {
                                                Field(job.kind.name, "${job.progressPercent}%")
                                                UsageBar(job.progressPercent / 100f)
                                            }
                                        }
                                    }
                                }
                                if (s.arrays.isEmpty()) item { MetricLabel("No RAID arrays") }
                            }
                        }
                    }
                }
            }
        }
    }
    review?.let { frozen ->
        ReviewDialog(frozen, online, dismiss = { review = null }) { entered ->
            val outcome = repo.dispatch(RaidRequest(frozen.op, entered, frozen.plan.identityToken))
            review = null
            result = outcome.message
            if (outcome.success) {
                haptic(HapticFeedbackType.Confirm)
                if ((frozen.op as? RaidOperation.ArrayAction)?.action == RaidArrayAction.Delete && selectedId != null) onDeleted()
            }
        }
    }
}
@Composable private fun DriveCard(s: RaidState, host: DemoState, d: RaidDrive, click: (() -> Unit)?, modifier: Modifier = Modifier, menu: @Composable () -> Unit) = StorageCard(click, modifier) {
    Row(verticalAlignment = Alignment.CenterVertically) { StorageIcon(); Spacer(Modifier.width(10.dp)); Column(Modifier.weight(1f)) { Text(d.model, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold); MetricLabel("/dev/${d.deviceName} · ${bytes(d.capacityBytes)}") }; menu() }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) { Badge(s.role(d)); Badge(d.health.name, statusTint(d.health.name)); Spacer(Modifier.weight(1f)); MetricLabel(d.temperatureC?.let { "$it °C" } ?: "— °C") }
    Capacity(raidDriveSpace(host, s, d))
}
@Composable private fun DriveDetail(s: RaidState, host: DemoState, d: RaidDrive, repo: RaidRepository, dev: Boolean, online: Boolean, offer: (RaidOperation) -> Unit) {
    LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
        item { DriveCard(s, host, d, null) { ActionMenu(d.model, online, choices = { driveChoices(repo, d, dev) }, choose = offer) } }
        s.activeJob(d.id)?.let { item(key = it.id) { JobCard(it) } }
        item { StorageCard { SectionTitle("Drive information"); Field("Serial", d.serial); Field("Type", d.kind.name); Field("Filesystem", d.filesystem.name); Field("Membership", s.role(d)); Field("SMART", d.smartSummary); val blockers = RaidRules.blockers(s, setOf(d.id)); if (blockers.isNotEmpty()) { HorizontalDivider(); MetricLabel(blockers.joinToString("\n")) } } }
        item { StorageCard { SectionTitle("Capacity"); Capacity(raidDriveSpace(host, s, d), true) } }
        item { IoHistory(host, listOf(d.deviceName)) }; item { Logs(s, d.id) }
    }
}
@Composable private fun ArrayDetail(s: RaidState, host: DemoState, a: RaidArray, repo: RaidRepository, online: Boolean, inspect: (String) -> Unit, offer: (RaidOperation) -> Unit) {
    var section by rememberSaveable(a.id) { mutableIntStateOf(0) }
    var direction by remember(a.id) { mutableIntStateOf(1) }
    Column(Modifier.padding(horizontal = 12.dp)) {
        Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                SectionTitle(a.name)
                MetricLabel("${a.discoveredLevel ?: a.level.label()} · ${a.id}")
            }
            val status = s.status(a).name
            Badge(status, statusTint(status))
            ActionMenu(a.name, online, choices = { arrayChoices(repo, s, a) }, choose = offer)
        }
        NexoraSegments(listOf("Overview", "Drives", "Performance", "Logs"), section, {
            direction = it.compareTo(section)
            section = it
        })
        MotionDestination(section, direction = direction, modifier = Modifier.weight(1f)) {
            LazyColumn(contentPadding = PaddingValues(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                when (section) {
                    0 -> {
                        s.activeJob(a.id)?.let { item(key = it.id) { JobCard(it) } }
                        item { StorageCard { SectionTitle("Capacity"); val space = raidArraySpace(a); Field("Usable", bytes(a.usable())); if (space?.used != null) { Capacity(space); Field("Filesystem available", bytes(space.available)) } else MetricLabel("Filesystem usage not measured") } }
                        item { StorageCard { Field("Members", "${a.members.count { it.status == RaidMemberStatus.Active }} / ${a.members.size} active"); Field("Spares", "${a.spares.size}"); Field("Filesystem", a.filesystem.name); Field("Mount", a.mountPath ?: "Unmounted"); if (a.mountPath != null && !s.mountedAvailable(a)) Badge("Volume unavailable", MaterialTheme.colorScheme.error); if (a.level == RaidLevel.RAID0) MetricLabel("No redundancy · no rebuild") } }
                    }
                    1 -> {
                        items(a.members.sortedBy { it.slot }, key = { "member-${it.slot}-${it.driveId}" }) { m -> val d = s.drive(m.driveId); StorageCard(onClick = d?.let { { inspect(it.id) } }, modifier = Modifier.animateItem(placementSpec = NexoraMotion.placement)) { Field("${if (a.level == RaidLevel.RAID10) "Pair ${m.slot / 2 + 1} · " else ""}Slot ${m.slot + 1}", d?.model ?: m.driveId); MetricLabel(d?.let { "/dev/${it.deviceName} · ${it.serial} · ${bytes(it.capacityBytes)}" } ?: m.driveId); Badge(m.status.name, statusTint(m.status.name)) } }
                        items(a.spares, key = { "spare-$it" }) { id -> val d = s.drive(id); StorageCard(onClick = { inspect(id) }, modifier = Modifier.animateItem(placementSpec = NexoraMotion.placement)) { Field("Spare", d?.model ?: id); MetricLabel(d?.serial ?: id) } }
                    }
                    2 -> { item { IoHistory(host, a.members.filter { it.status != RaidMemberStatus.Missing }.mapNotNull { s.drive(it.driveId)?.deviceName }, true) }; s.jobs.lastOrNull { it.targetId == a.id }?.let { item { JobCard(it) } } }
                    3 -> item { Logs(s, a.id) }
                }
            }
        }
    }
}
@Composable private fun Logs(s: RaidState, id: String) = StorageCard {
    SectionTitle("Activity"); val related = s.array(id)?.members?.map { it.driveId }.orEmpty() + id; val logs = s.logs.asReversed().filter { it.targetId in related }
    if (logs.isEmpty()) MetricLabel("No activity yet") else logs.forEach { val time = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneOffset.UTC).format(Instant.ofEpochMilli(it.at)); MetricLabel("$time  ${it.message}") }
}
