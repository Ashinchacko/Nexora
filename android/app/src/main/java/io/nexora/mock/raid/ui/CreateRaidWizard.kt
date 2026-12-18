package io.nexora.mock.raid.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.*
import io.nexora.mock.raid.data.*

@Composable internal fun CreateRaidWizard(repo: RaidRepository, s: RaidState, online: Boolean, modifier: Modifier, onCancel: () -> Unit, onCreated: (String) -> Unit) {
    var step by rememberSaveable { mutableIntStateOf(0) }; var advanced by rememberSaveable { mutableStateOf(false) }; var level by rememberSaveable { mutableStateOf(RaidLevel.RAID1) }
    var ids by rememberSaveable { mutableStateOf(arrayListOf<String>()) }; var name by rememberSaveable { mutableStateOf("") }; var filesystem by rememberSaveable { mutableStateOf(RaidFilesystem.EXT4) }; var mount by rememberSaveable { mutableStateOf(true) }
    var review by remember(repo) { mutableStateOf<OperationReview?>(null) }; var typed by remember(review) { mutableStateOf("") }; var error by remember { mutableStateOf("") }
    val page = if (step == 3 && review == null) 2 else step
    var direction by remember { mutableIntStateOf(1) }
    val haptic = rememberNexoraHaptics()
    fun back() { error = ""; if (page == 0) onCancel() else { direction = -1; step = page - 1; review = null } }
    BackHandler { back() }
    val available = s.drives.filter { d -> d.connected && d.health == RaidDriveHealth.Healthy && d.filesystem == RaidFilesystem.Unformatted && s.activeJob(d.id) == null && RaidRules.blockers(s, setOf(d.id)).isEmpty() }
    val cap = runCatching { RaidRules.capacity(level, ids.map { s.drive(it)!!.capacityBytes }) }.getOrNull()
    val op = RaidOperation.Create(name, level, ids.toList(), filesystem, advanced, mount)
    val plan = if (page == 2) repo.preview(op) else null
    Column(modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) { Text("Create RAID array", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge); MotionTextButton(onClick = onCancel) { Text("Cancel") } }
        Field("Step ${page + 1} of 4", listOf("Level", "Drives", "Volume", "Review")[page]); UsageBar((page + 1) / 4f)
        MotionDestination(page, direction = direction, modifier = Modifier.weight(1f)) {
            key(page) {
                LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    when (page) {
                        0 -> {
                            item { SectionTitle("Choose RAID level") }
                            val levels = listOf(RaidLevel.RAID1, RaidLevel.RAID10) + if (advanced) listOf(RaidLevel.RAID0) else emptyList()
                            levels.forEach { l -> item(key = l.name) { StorageCard(onClick = { level = l }, modifier = Modifier.animateItem(placementSpec = NexoraMotion.placement)) { Row(verticalAlignment = Alignment.CenterVertically) { RadioButton(selected = level == l, onClick = null); Spacer(Modifier.width(10.dp)); Column(Modifier.weight(1f)) { Text(l.label(), style = MaterialTheme.typography.titleSmall); MetricLabel(when (l) { RaidLevel.RAID1 -> "Mirror · 2+ drives"; RaidLevel.RAID10 -> "Striped mirror pairs · 4+ drives, even count"; else -> "Stripe · 2+ drives" }) }; if (l == RaidLevel.RAID1) Badge("Recommended") else if (l == RaidLevel.RAID0) Badge("Advanced", attentionColor()) } } } }
                            item { MotionTextButton(onClick = { advanced = !advanced; if (!advanced && level == RaidLevel.RAID0) level = RaidLevel.RAID1 }) { Text(if (advanced) "Hide advanced" else "Show advanced") } }
                            if (level == RaidLevel.RAID0) item { Text("No redundancy. One failed drive loses the entire array; RAID 0 cannot rebuild.", color = attentionColor(), style = MaterialTheme.typography.bodyMedium) }
                        }
                        1 -> {
                            item { SectionTitle(if (level == RaidLevel.RAID10) "Select 4 or more drives in pairs" else "Select at least 2 drives") }
                            available.forEach { drive ->
                                item(key = drive.id) {
                                    val selected = drive.id in ids
                                    StorageCard(
                                        onClick = {
                                            ids = ArrayList(if (selected) ids - drive.id else ids + drive.id)
                                            haptic(HapticFeedbackType.SegmentTick)
                                        },
                                        modifier = Modifier.animateItem(placementSpec = NexoraMotion.placement),
                                    ) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Checkbox(selected, null)
                                            Spacer(Modifier.width(8.dp))
                                            Column(Modifier.weight(1f)) {
                                                Text(drive.model, style = MaterialTheme.typography.titleSmall)
                                                MetricLabel("${drive.deviceName} · ${drive.serial} · ${bytes(drive.capacityBytes)}")
                                            }
                                            if (selected && level == RaidLevel.RAID10) {
                                                Badge("Pair ${ids.indexOf(drive.id) / 2 + 1}")
                                            }
                                        }
                                    }
                                }
                            }
                            if (available.isEmpty()) item { Text("No eligible drives", color = attentionColor()) }
                            item { StorageCard { Field("Selected", "${ids.size}"); Field("Raw", bytes(ids.mapNotNull { s.drive(it)?.capacityBytes }.fold(java.math.BigInteger.ZERO) { total, n -> total + java.math.BigInteger.valueOf(n) }.takeIf { it.bitLength() < 64 }?.toLong())); Field("Estimated usable", bytes(cap?.usableBytes)); if ((cap?.wastedBytes ?: 0) > 0) MetricLabel("Unequal members · ${bytes(cap?.wastedBytes)} unused") } }
                        }
                        2 -> {
                            item { SectionTitle("Configure volume") }; item { OutlinedTextField(name, { name = it.take(32) }, modifier = Modifier.fillMaxWidth(), label = { Text("Array name") }, singleLine = true) }
                            item { StorageCard { Text("Filesystem", style = MaterialTheme.typography.titleSmall); Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { listOf(RaidFilesystem.EXT4, RaidFilesystem.XFS, RaidFilesystem.Unformatted).forEach { fs -> FilterChip(filesystem == fs, { filesystem = fs; if (fs == RaidFilesystem.Unformatted) mount = false }, label = { Text(fs.name) }) } } } }
                            item { StorageCard { Row(Modifier.fillMaxWidth().toggleable(value = mount, enabled = filesystem != RaidFilesystem.Unformatted, role = Role.Switch, onValueChange = { mount = it }), verticalAlignment = Alignment.CenterVertically) { Column(Modifier.weight(1f)) { Text("Mount in Files"); if (mount) MetricLabel("/mnt/array-${s.nextId}") }; Switch(mount, null, enabled = filesystem != RaidFilesystem.Unformatted) } } }
                            if (name.isNotEmpty() && plan != null && !plan.allowed) item(key = "validation") { Text(plan.blockers.joinToString("; "), modifier = Modifier.animateItem(placementSpec = NexoraMotion.placement), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                        }
                        3 -> review?.let { r -> val create = r.op as RaidOperation.Create
                            item { SectionTitle("Review & create") }; item { StorageCard { Field("Name", create.name); Field("Level", create.level.label()); Field("Raw", bytes(r.plan.capacity?.rawBytes)); Field("Usable", bytes(r.plan.capacity?.usableBytes)); if ((r.plan.capacity?.wastedBytes ?: 0) > 0) Field("Unequal-size waste", bytes(r.plan.capacity?.wastedBytes)); Field("Filesystem", create.filesystem.name); Field("Mount", if (create.mount) "/mnt/array-${r.snapshot.nextId}" else "Unmounted"); if (create.level == RaidLevel.RAID0) Text("RAID 0 has no recovery after member loss.", color = attentionColor()) } }
                            item { StorageCard { SectionTitle("Affected drives"); ReviewSummary(r) } }; item { Text("Type ${r.plan.confirmation}", style = MaterialTheme.typography.labelLarge); OutlinedTextField(typed, { typed = it }, label = { Text("Confirmation") }, singleLine = true, modifier = Modifier.fillMaxWidth()) }
                        }
                    }
                    if (error.isNotEmpty() || !online) item(key = "feedback") {
                        Text(
                            if (online) error else "Host offline",
                            modifier = Modifier.animateItem(placementSpec = NexoraMotion.placement),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (page > 0) MotionOutlinedButton(onClick = ::back) { Text("Back") }
            PrimaryButton(
                onClick = {
                    error = ""
                    direction = 1
                    when (page) {
                        0, 1 -> step = page + 1
                        2 -> {
                            val preview = repo.preview(op)
                            if (preview.allowed) {
                                review = OperationReview(op, preview, s)
                                step = 3
                            } else {
                                error = preview.blockers.joinToString("; ")
                            }
                        }
                        3 -> review?.let { frozen ->
                            val outcome = repo.dispatch(RaidRequest(frozen.op, typed, frozen.plan.identityToken))
                            if (outcome.success) {
                                haptic(HapticFeedbackType.Confirm)
                                onCreated("array-${frozen.snapshot.nextId}")
                            } else {
                                error = outcome.message
                                direction = -1
                                step = 2
                                review = null
                            }
                        }
                    }
                },
                enabled = online && when (page) {
                    1 -> cap != null && ids.all { selected -> available.any { it.id == selected } }
                    2 -> plan?.allowed == true
                    3 -> typed == review?.plan?.confirmation
                    else -> true
                },
                modifier = Modifier.weight(1f),
            ) {
                Text(when (page) { 2 -> "Review"; 3 -> "Create array"; else -> "Next" })
            }
        }
    }
}
