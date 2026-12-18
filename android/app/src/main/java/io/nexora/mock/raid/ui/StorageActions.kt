package io.nexora.mock.raid.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import io.nexora.mock.R
import io.nexora.mock.design.*
import io.nexora.mock.raid.data.*

internal data class Choice(val label: String, val op: RaidOperation)
internal data class OperationReview(val op: RaidOperation, val plan: RaidPreview, val snapshot: RaidState)
internal fun driveChoices(repo: RaidRepository, d: RaidDrive, debug: Boolean): List<Choice> = buildList {
    fun add(label: String, action: RaidDriveAction, fs: RaidFilesystem = RaidFilesystem.Unformatted) { add(Choice(label, RaidOperation.DriveAction(d.id, action, fs))) }
    add("SMART short test", RaidDriveAction.SmartShort); add("SMART extended test", RaidDriveAction.SmartLong)
    add("Prepare for RAID", RaidDriveAction.Prepare); add("Reset RAID metadata", RaidDriveAction.ResetMetadata)
    RaidFilesystem.entries.forEach { fs -> add(if (fs == RaidFilesystem.Unformatted) "Clear filesystem" else "Format as ${fs.name}", RaidDriveAction.Format, fs) }
    add("Secure erase", RaidDriveAction.SecureErase); add("Safely disconnect", RaidDriveAction.Disconnect)
    if (debug) add(Choice("Simulate member failure", RaidOperation.InjectFailure(d.id)))
}.filter { repo.preview(it.op).allowed }
internal fun arrayChoices(repo: RaidRepository, s: RaidState, a: RaidArray): List<Choice> = buildList {
    RaidArrayAction.entries.forEach { action -> add(Choice(if (action == RaidArrayAction.Delete) "Delete array" else action.name, RaidOperation.ArrayAction(a.id, action))) }
    if (a.level in setOf(RaidLevel.RAID1, RaidLevel.RAID10)) {
        val candidates = s.drives.filter { s.owner(it.id) == null || it.id in a.spares }
        candidates.forEach { d -> add(Choice("Add spare · ${d.deviceName}", RaidOperation.AddSpare(a.id, d.id))) }
        a.members.filter { it.status in setOf(RaidMemberStatus.Failed, RaidMemberStatus.Missing) }.forEach { m ->
            val failed = s.drive(m.driveId)?.deviceName ?: m.driveId
            add(Choice("Remove failed · $failed", RaidOperation.RemoveFailed(a.id, m.driveId)))
            candidates.forEach { d -> add(Choice("Replace $failed with ${d.deviceName}", RaidOperation.Replace(a.id, m.driveId, d.id))) }
        }
    }
}.filter { repo.preview(it.op).allowed }
@Composable internal fun ActionMenu(name: String, online: Boolean, details: (() -> Unit)? = null, choices: () -> List<Choice>, choose: (RaidOperation) -> Unit) {
    var opened by remember(name) { mutableStateOf(false) }
    Box {
        MotionIconButton(onClick = { opened = true }) { Icon(painterResource(R.drawable.ic_more), "Actions for $name", Modifier.size(20.dp)) }
        if (opened) DropdownMenu(true, { opened = false }, Modifier.heightIn(max = 420.dp)) {
            if (details != null) DropdownMenuItem(text = { Text("Details") }, onClick = { opened = false; details() })
            val available = if (online) choices() else emptyList()
            available.forEach { choice -> DropdownMenuItem(text = { Text(choice.label) }, onClick = { opened = false; choose(choice.op) }) }
            if (details == null && available.isEmpty()) DropdownMenuItem(text = { Text(if (!online) "Host offline" else "No available actions") }, onClick = {}, enabled = false)
        }
    }
}
internal fun RaidOperation.ids(s: RaidState): List<String> {
    fun array(id: String): List<String> = listOf(id) + s.array(id)?.let { a -> a.members.map { it.driveId } + a.spares }.orEmpty()
    return when (this) {
        is RaidOperation.Create -> driveIds; is RaidOperation.ArrayAction -> array(arrayId); is RaidOperation.Replace -> array(arrayId) + replacementDriveId
        is RaidOperation.AddSpare -> array(arrayId) + driveId; is RaidOperation.RemoveFailed -> array(arrayId); is RaidOperation.DriveAction -> listOf(driveId); is RaidOperation.InjectFailure -> listOf(driveId)
    }.distinct()
}
private fun RaidOperation.impact(): String = when (this) {
    is RaidOperation.Create -> "Selected drives will become array members. Existing contents on those drives will be lost."
    is RaidOperation.InjectFailure -> "Marks this member failed. Its array may lose access to all files."
    is RaidOperation.Replace -> "Overwrites the replacement with a surviving copy. The failed member is detached."
    is RaidOperation.AddSpare -> "Reserves this drive for the array. Rebuild may overwrite its contents."
    is RaidOperation.RemoveFailed -> "Detaches the failed member; its slot stays missing."
    is RaidOperation.ArrayAction -> when (action) {
        RaidArrayAction.Assemble -> "Assemble the existing members without formatting them."
        RaidArrayAction.Stop -> "Stops the array; its volume will be unavailable."
        RaidArrayAction.Delete -> "Deletes array metadata. Its filesystem and files will no longer be accessible."
        RaidArrayAction.Mount -> "Expose this volume in Files."; RaidArrayAction.Unmount -> "Remove access in Files. Stored contents are retained."
        RaidArrayAction.Rebuild -> "Writes surviving data to the spare and fills the failed slot."
        RaidArrayAction.Resync -> "Resynchronizes redundant copies on these members."; RaidArrayAction.Check -> "Read-only array consistency check."
    }
    is RaidOperation.DriveAction -> when (action) {
        RaidDriveAction.Prepare -> "Writes preparation metadata on this unformatted drive."
        RaidDriveAction.ResetMetadata -> "Removes RAID preparation metadata only. This is not a wipe."
        RaidDriveAction.Format -> "${if (filesystem == RaidFilesystem.Unformatted) "Clears the filesystem" else "Creates an ${filesystem.name} filesystem"}. Existing files on this drive will be lost."
        RaidDriveAction.SecureErase -> "Erases all contents and metadata from this drive in the simulation."
        RaidDriveAction.Disconnect -> "Disconnects this removable drive from the inventory."
        RaidDriveAction.SmartShort, RaidDriveAction.SmartLong -> "Reads drive health without changing stored data."
    }
}
@Composable internal fun ReviewSummary(review: OperationReview) {
    val s = review.snapshot; val ids = review.op.ids(s); val topo = RaidRules.topology(s)
    val related = ids.toMutableSet(); do { val count = related.size; topo.forEach { if (it.dependsOn.any(related::contains)) related.add(it.id) } } while (count != related.size)
    val consumers = topo.filter { it.id in related && it.kind !in setOf(RaidNodeKind.Drive, RaidNodeKind.Partition, RaidNodeKind.Filesystem) }.map { it.label }.distinct()
    when (val op = review.op) {
        is RaidOperation.Replace -> { Field("Failed slot", s.drive(op.failedDriveId)?.serial ?: op.failedDriveId); Field("Overwrite replacement", s.drive(op.replacementDriveId)?.serial ?: op.replacementDriveId) }
        is RaidOperation.RemoveFailed -> Field("Detach", s.drive(op.driveId)?.serial ?: op.driveId)
        is RaidOperation.AddSpare -> Field("Reserve spare", s.drive(op.driveId)?.serial ?: op.driveId)
        is RaidOperation.ArrayAction -> if (op.action == RaidArrayAction.Rebuild) { val a = s.array(op.arrayId); val spare = a?.spares?.firstOrNull { id -> s.drive(id)?.let { it.connected && it.health == RaidDriveHealth.Healthy && it.capacityBytes >= a.componentBytes } == true }; Field("Overwrite spare", spare?.let { s.drive(it)?.serial } ?: "—") }
        else -> Unit
    }
    ids.forEach { id -> s.drive(id)?.let { d -> Text(d.model, style = MaterialTheme.typography.labelLarge); MetricLabel("${d.deviceName} · ${d.serial} · ${bytes(d.capacityBytes)} · ${s.role(d)}") }; s.array(id)?.let { a -> Text("${a.name} · ${a.id}", style = MaterialTheme.typography.titleSmall); MetricLabel("${a.level.label()} · ${s.status(a)} · ${a.mountPath ?: "Unmounted"}") } }
    Field("Dependencies", consumers.joinToString(", ").ifEmpty { "None" }); Text(review.op.impact(), style = MaterialTheme.typography.bodySmall, color = attentionColor())
}
@Composable internal fun ReviewDialog(review: OperationReview, online: Boolean, dismiss: () -> Unit, submit: (String) -> Unit) {
    var typed by remember(review) { mutableStateOf("") }
    val diagnostic = (review.op as? RaidOperation.DriveAction)?.action in setOf(RaidDriveAction.SmartShort, RaidDriveAction.SmartLong) || (review.op as? RaidOperation.ArrayAction)?.action == RaidArrayAction.Check
    NexoraDialog(onDismissRequest = dismiss, title = { Text(if (diagnostic) "Run diagnostic?" else "Confirm storage change") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) { ReviewSummary(review)
            if (!diagnostic) { Text("Type ${review.plan.confirmation}", style = MaterialTheme.typography.labelLarge); OutlinedTextField(typed, { typed = it }, singleLine = true, label = { Text("Confirmation") }) }
            if (!online) Text("Host offline", color = MaterialTheme.colorScheme.error)
        }
    }, confirmButton = { PrimaryButton(onClick = { submit(if (diagnostic) review.plan.confirmation else typed) }, enabled = online && (diagnostic || typed == review.plan.confirmation)) { Text(if (diagnostic) "Run" else "Confirm") } }, dismissButton = { MotionTextButton(onClick = dismiss) { Text("Cancel") } })
}
