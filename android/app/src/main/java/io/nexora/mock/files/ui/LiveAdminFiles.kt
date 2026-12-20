package io.nexora.mock.files.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.NexoraSegments
import io.nexora.mock.design.PrimaryButton
import io.nexora.mock.files.live.AdminFileChange
import io.nexora.mock.files.live.AdminFileOperation
import io.nexora.mock.files.live.AdminFileRequest
import io.nexora.mock.files.live.FileTarget
import io.nexora.mock.files.live.LiveEntry
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

internal class AdminFilesPassword {
    val awaiting = MutableStateFlow(false)
    private val answers = Channel<CharArray>(1, onUndeliveredElement = { it.fill('\u0000') })

    fun receive(): CharArray? {
        awaiting.value = true
        return try {
            runBlocking { withTimeoutOrNull(75_000) { answers.receiveCatching().getOrNull() } }
        } finally {
            awaiting.value = false
            answers.cancel()
        }
    }

    fun answer(password: CharArray?) {
        if (password == null) answers.cancel()
        else if (answers.trySend(password).isFailure) password.fill('\u0000')
        awaiting.value = false
    }
}

@Composable
internal fun AdminFileReview(request: AdminFileRequest, account: String?, dismiss: () -> Unit, authorize: () -> Unit) {
    val change = request.change
    val description = when (change.operation) {
        AdminFileOperation.Delete -> if (change.entry?.directory == true) "This permanently deletes the folder and its contents."
            else "This permanently deletes the file."
        AdminFileOperation.Copy, AdminFileOperation.Move, AdminFileOperation.Rename -> "An existing item at the destination is preserved."
        AdminFileOperation.Permissions -> buildString {
            append("Mode ${change.mode?.toString(8)?.padStart(4, '0')}")
            change.fileMode?.let { append(" for folders and ${it.toString(8).padStart(4, '0')} for files") }
            if (change.recursive) append(" throughout the selected folder")
            append('.')
        }
        AdminFileOperation.Ownership -> listOfNotNull(
            change.ownerUid?.let { "UID $it" }, change.ownerGid?.let { "GID $it" },
            "including contents".takeIf { change.recursive },
        ).joinToString(" · ")
        AdminFileOperation.Acl -> {
            val identity = if (change.aclType == "user") "UID ${change.aclId}" else "GID ${change.aclId}"
            change.aclMode?.let { "Set $identity permissions to $it." } ?: "Remove the access entry for $identity."
        }
        AdminFileOperation.GrantRoot -> "Grant the paired Linux account permission to create and manage entries at this mount root."
        else -> null
    }
    NexoraDialog(
        onDismissRequest = dismiss,
        title = { Text("${change.operation.reviewTitle} as administrator?") },
        text = {
            Column(Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(request.path, fontFamily = FontFamily.Monospace)
                request.destination?.let { Text("Destination", style = MaterialTheme.typography.labelMedium)
                    Text(it, fontFamily = FontFamily.Monospace) }
                description?.let { Text(it) }
                account?.let { Text("Linux account · $it", style = MaterialTheme.typography.labelMedium) }
            }
        },
        dismissButton = { MotionTextButton(onClick = dismiss) { Text("Cancel") } },
        confirmButton = { PrimaryButton(onClick = authorize) { Text("Continue") } },
    )
}

@Composable
internal fun AdminPermissionsDialog(
    target: FileTarget,
    entry: LiveEntry,
    identity: String,
    acl: String?,
    dismiss: () -> Unit,
    review: (AdminFileChange) -> Unit,
) {
    var tab by remember(target) { mutableIntStateOf(0) }
    var mode by remember(target) { mutableStateOf(entry.permissions) }
    var filesMode by remember(target) { mutableStateOf("0644") }
    var uid by remember(target) { mutableStateOf("") }
    var gid by remember(target) { mutableStateOf("") }
    var recursive by remember(target) { mutableStateOf(false) }
    var aclGroup by remember(target) { mutableStateOf(false) }
    var aclAccount by remember(target) { mutableStateOf("") }
    var aclMode by remember(target) { mutableStateOf("r--") }
    var aclRemove by remember(target) { mutableStateOf(false) }
    val folderBits = mode.toIntOrNull(8)?.takeIf { it in 0..511 && mode.length in 3..4 }
    val fileBits = filesMode.toIntOrNull(8)?.takeIf { it in 0..511 && filesMode.length in 3..4 }
    val owner = uid.toLongOrNull()?.takeIf { it in 0..Int.MAX_VALUE.toLong() }
    val group = gid.toLongOrNull()?.takeIf { it in 0..Int.MAX_VALUE.toLong() }
    val accountId = aclAccount.toLongOrNull()?.takeIf { it in 0..Int.MAX_VALUE.toLong() && (aclGroup || it != entry.ownerUid) }
    val valid = when (tab) {
        0 -> folderBits != null && (!recursive || fileBits != null)
        1 -> (owner != null || group != null) && (uid.isEmpty() || owner != null) && (gid.isEmpty() || group != null)
        else -> accountId != null && (aclRemove || Regex("[r-][w-][x-]").matches(aclMode))
    }
    NexoraDialog(
        onDismissRequest = dismiss,
        title = { Text("Administrator permissions") },
        text = {
            Column(Modifier.heightIn(max = 350.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                NexoraSegments(listOf("Mode", "Ownership", "ACL"), tab, { tab = it })
                if (tab == 0) {
                    OutlinedTextField(mode, { if (it.length <= 4 && it.all { digit -> digit in '0'..'7' }) mode = it },
                        singleLine = true, modifier = Modifier.fillMaxWidth(), label = { Text("Octal mode") })
                    if (recursive) OutlinedTextField(filesMode, {
                        if (it.length <= 4 && it.all { digit -> digit in '0'..'7' }) filesMode = it
                    }, singleLine = true, modifier = Modifier.fillMaxWidth(), label = { Text("File mode") })
                } else if (tab == 1) {
                    OutlinedTextField(uid, { if (it.length <= 10 && it.all(Char::isDigit)) uid = it },
                        singleLine = true, modifier = Modifier.fillMaxWidth(), label = { Text("Owner UID") },
                        placeholder = { Text(entry.ownerUid?.toString() ?: "Keep existing") })
                    OutlinedTextField(gid, { if (it.length <= 10 && it.all(Char::isDigit)) gid = it },
                        singleLine = true, modifier = Modifier.fillMaxWidth(), label = { Text("Group GID") },
                        placeholder = { Text(entry.groupGid?.toString() ?: "Keep existing") })
                } else {
                    acl?.let { Text(it, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
                    NexoraSegments(listOf("User", "Group"), if (aclGroup) 1 else 0, {
                        aclGroup = it == 1
                        aclAccount = ""
                    })
                    OutlinedTextField(aclAccount, { if (it.length <= 10 && it.all(Char::isDigit)) aclAccount = it },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                        label = { Text(if (aclGroup) "Named group GID" else "Named user UID") })
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(aclRemove, { aclRemove = it })
                        Text("Remove entry")
                    }
                    if (!aclRemove) OutlinedTextField(
                        aclMode, { if (it.length <= 3 && it.all { char -> char in "rwx-" }) aclMode = it },
                        singleLine = true, modifier = Modifier.fillMaxWidth(), label = { Text("Permissions") },
                        supportingText = { Text("Use a three-character mode such as rw-.") },
                    )
                }
                if (entry.directory && tab != 2) Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(recursive, { recursive = it })
                    Text("Include folder contents")
                }
            }
        },
        dismissButton = { MotionTextButton(onClick = dismiss) { Text("Cancel") } },
        confirmButton = {
            PrimaryButton(enabled = valid, onClick = {
                val operation = when (tab) {
                    0 -> AdminFileOperation.Permissions
                    1 -> AdminFileOperation.Ownership
                    else -> AdminFileOperation.Acl
                }
                review(AdminFileChange(operation, target, entry, identity,
                    mode = folderBits.takeIf { tab == 0 }, fileMode = fileBits.takeIf { tab == 0 && recursive },
                    ownerUid = owner.takeIf { tab == 1 }, ownerGid = group.takeIf { tab == 1 }, recursive = recursive && tab != 2,
                    aclType = (if (aclGroup) "group" else "user").takeIf { tab == 2 }, aclId = accountId.takeIf { tab == 2 },
                    aclMode = aclMode.takeIf { tab == 2 && !aclRemove }))
            }) { Text("Review") }
        },
    )
}
