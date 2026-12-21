package io.nexora.mock.raid.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.PrimaryButton
import io.nexora.mock.design.formatBytes
import io.nexora.mock.raid.provision.RaidDeletionReview

@Composable
internal fun RaidDeletionDialog(
    preliminary: RaidDeletionReview,
    verified: RaidDeletionReview?,
    loading: Boolean,
    error: String?,
    canInspect: Boolean,
    onInspect: () -> Unit,
    onDismiss: () -> Unit,
    onDelete: () -> Unit,
    onOpenFiles: (() -> Unit)? = null,
) {
    val review = verified ?: preliminary
    val confirmed = verified?.inspectionTicket != null && verified.ready
    var advanced by remember(preliminary.uuid) { mutableStateOf(false) }
    val danger = MaterialTheme.colorScheme.error
    val type = when (review.profile) {
        "single" -> "Standalone storage"
        "raid0" -> "RAID 0"
        "raid1" -> "RAID 1"
        "raid10" -> "RAID 10"
        else -> "Btrfs storage"
    }
    val drives = review.members.size.takeIf { it > 0 }?.let { "$it " + if (it == 1) "drive" else "drives" }
    val applications = verified?.blockers.orEmpty().filter { it.startsWith("Podman or service definition") }
    NexoraDialog(
        onDismissRequest = onDismiss,
        title = { Text("Delete ${review.name}?") },
        text = {
            Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(listOfNotNull(type, drives).joinToString(" · "))
                val used = review.usedBytes
                val total = review.totalBytes
                if (used != null && total != null && used <= total) {
                    Text("${formatBytes(used)} of ${formatBytes(total)} used")
                }
                Text("Deleting this storage removes its filesystem. All files and snapshots on it will be lost.",
                    color = danger)
                when {
                    loading -> Text("Checking storage…")
                    error != null -> Text(error, color = danger)
                    verified == null && !canInspect -> Text("Connect to a server with the updated storage helper to check this volume.")
                    verified == null -> Text("Administrator authentication is required to check whether this storage is in use.")
                    confirmed -> Text("The safety check found no active applications or other blocking dependencies. This action cannot be undone.")
                    else -> {
                        verified.blockers.map(::deletionBlockerMessage).distinct().forEach { Text(it, color = danger) }
                        if (applications.isEmpty() && onOpenFiles != null &&
                            verified.blockers.any { it.startsWith("SSH transfer") || it.startsWith("Process:") }) {
                            MotionTextButton(onClick = { onDismiss(); onOpenFiles() }) { Text("Open in Files") }
                        }
                    }
                }
                MotionTextButton(onClick = { advanced = !advanced }) {
                    Text(if (advanced) "Hide advanced details" else "Advanced details")
                }
                if (advanced) {
                    Field("Filesystem UUID", review.uuid)
                    Field("Mount points", review.mounts.ifEmpty { listOf(review.mount) }.joinToString("\n"))
                    review.members.forEach { Field(it.path, listOf(it.model, it.serial).filter(String::isNotBlank).joinToString(" · ")) }
                    if (review.startupMounts.isNotEmpty()) Field("fstab mount entries", review.startupMounts.joinToString("\n"))
                    if (review.dependencies.isNotEmpty()) Field("Mount dependencies", review.dependencies.joinToString("\n"))
                    verified?.blockers.orEmpty().forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            }
        },
        dismissButton = { MotionTextButton(onClick = onDismiss) { Text("Cancel") } },
        confirmButton = {
            if (confirmed) {
                PrimaryButton(onClick = onDelete, enabled = !loading && canInspect,
                    colors = ButtonDefaults.buttonColors(containerColor = danger, contentColor = MaterialTheme.colorScheme.onError)) {
                    Text(if (review.standalone) "Delete storage" else "Delete RAID")
                }
            } else {
                PrimaryButton(onClick = onInspect, enabled = canInspect && !loading) {
                    Text(if (verified != null || error != null) "Check again" else "Check storage")
                }
            }
        },
    )
}

private fun deletionBlockerMessage(blocker: String): String = when {
    blocker.startsWith("SSH transfer") -> "A file operation or SSH session is using this storage. Close it and check again."
    blocker.startsWith("Podman or service definition") ->
        "${blocker.substringAfterLast(": ").removeSuffix(".container").removeSuffix(".service")} is configured to use this storage. Relocate it before deleting the storage."
    blocker.startsWith("Process:") || blocker.startsWith("Mount namespace") ->
        "A running application is using this storage. Close it and check again."
    blocker.contains("Snapper", true) || blocker.contains("Backup", true) ->
        "A backup or snapshot configuration uses this storage and must be resolved first."
    blocker.contains("protected", true) || blocker.contains("boot", true) ->
        "A protected drive cannot be deleted."
    else -> "Nexora could not verify whether this storage is safe to remove. Please retry."
}
