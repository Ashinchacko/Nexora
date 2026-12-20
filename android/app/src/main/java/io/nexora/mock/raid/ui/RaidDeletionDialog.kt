package io.nexora.mock.raid.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.PrimaryButton
import io.nexora.mock.design.formatBytes
import io.nexora.mock.raid.provision.RaidDeletionReview

@Composable
internal fun RaidDeletionDialog(
    review: RaidDeletionReview?, canAuthorize: Boolean, loading: Boolean, error: String?,
    standalone: Boolean, onRefresh: () -> Unit, onDismiss: () -> Unit,
    onAuthorize: (RaidDeletionReview, String, Boolean) -> Unit,
) {
    var name by remember(review?.reviewId) { mutableStateOf("") }
    var confirmed by remember(review?.reviewId) { mutableStateOf(false) }
    val ready = canAuthorize && review?.ready == true
    val errorColor = MaterialTheme.colorScheme.error
    NexoraDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (standalone) "Remove standalone storage" else "Delete RAID array") },
        text = {
            Column(
                Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (review == null) {
                    Text(error ?: if (loading) "Checking the storage volume…" else
                        "The server has no verified removal review for this volume.")
                    MotionTextButton(onClick = onRefresh, enabled = !loading) { Text("Refresh review") }
                } else {
                    Field(if (standalone) "Storage name" else "Array name", review.name)
                    Field(if (standalone) "Filesystem profile" else "RAID profile", when (review.profile.lowercase()) {
                        "single" -> "Standalone Btrfs"
                        "raid0" -> "Btrfs RAID 0"
                        "raid1" -> "Btrfs RAID 1"
                        "raid10" -> "Btrfs RAID 10"
                        else -> review.profile.ifBlank { "Unavailable" }
                    })
                    Field("Mount points", review.mounts.ifEmpty { listOf(review.mount) }.joinToString("\n"))
                    Field("Filesystem UUID", review.uuid)
                    Field("Total capacity", formatBytes(review.totalBytes))
                    Field("Used capacity", formatBytes(review.usedBytes))
                    Field("Local snapshots", review.snapshotCount?.toString() ?: "Unavailable")
                    review.subvolumeCount?.let { Field("Subvolumes", it.toString()) }
                    review.members.forEach { member ->
                        val detail = listOfNotNull(member.model.ifBlank { "Unknown drive" },
                            member.serial.ifBlank { "Serial unavailable" }, member.sizeBytes?.let(::formatBytes))
                        Field(member.path, detail.joinToString(" · "))
                    }
                    Field("Applications and backups", review.dependencies.joinToString("\n").ifBlank { "None reported" })
                    if (review.blockers.isNotEmpty()) {
                        Text(if (standalone) "Resolve before removal" else "Resolve before deletion",
                            color = errorColor, style = MaterialTheme.typography.titleSmall)
                        review.blockers.forEach { Text(it, color = errorColor) }
                    }
                    if (review.ready && standalone) {
                        Text("This unmounts the volume and removes its startup mount entry. Files and snapshots stay on the drive.")
                        Text("Use Wipe drive separately if you want to clear the filesystem signatures.")
                    } else if (review.ready) {
                        Text("Deleting this array destroys normal access to its files, subvolumes, and local snapshots.",
                            color = errorColor, style = MaterialTheme.typography.titleSmall)
                        Text("The worker removes filesystem signatures. Secure physical erasure is a separate operation.")
                    }
                    if (ready) {
                        OutlinedTextField(
                            value = name, onValueChange = { if (it.length <= review.name.length) name = it },
                            modifier = Modifier.fillMaxWidth(), singleLine = true,
                            label = { Text(if (standalone) "Type the exact storage name" else "Type the exact array name") },
                        )
                        Row(
                            Modifier.fillMaxWidth().toggleable(confirmed, role = Role.Checkbox) { confirmed = it }
                                .padding(vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(confirmed, onCheckedChange = null)
                            Text(if (standalone) "I confirm removal of this storage mount."
                                else "I confirm deletion of this RAID array.")
                        }
                    } else if (review.ready) {
                        Text(error ?: if (loading) "Updating the review…" else
                            "A fresh review and an idle storage worker are required.")
                    }
                    if (!ready) MotionTextButton(onClick = onRefresh, enabled = !loading) { Text("Refresh review") }
                }
            }
        },
        dismissButton = { MotionTextButton(onClick = onDismiss) { Text("Cancel") } },
        confirmButton = {
            PrimaryButton(
                onClick = { review?.let { onAuthorize(it, name, confirmed) } },
                enabled = ready && !loading && review.confirmed(name, confirmed),
                colors = ButtonDefaults.buttonColors(containerColor = errorColor, contentColor = MaterialTheme.colorScheme.onError),
            ) { Text("Authorize") }
        },
    )
}
