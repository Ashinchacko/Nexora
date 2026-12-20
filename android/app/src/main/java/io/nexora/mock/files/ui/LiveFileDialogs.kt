package io.nexora.mock.files.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraBottomSheet
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.NexoraSegments
import io.nexora.mock.design.PrimaryButton
import io.nexora.mock.design.formatBytes
import io.nexora.mock.files.live.FileTarget
import io.nexora.mock.files.live.LiveFileAccess
import io.nexora.mock.files.live.LiveEntry
import io.nexora.mock.files.live.FilesDataSource
import io.nexora.mock.files.live.LiveFilesFailure
import io.nexora.mock.files.live.LiveLocation
import io.nexora.mock.files.live.RemoteEntryKind
import io.nexora.mock.files.live.SftpPathPolicy
import io.nexora.mock.files.live.validLiveFileName
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@Composable
internal fun LiveNameDialog(
    originalName: String?,
    busy: Boolean,
    writable: Boolean,
    error: String?,
    onEdit: () -> Unit,
    dismiss: () -> Unit,
    createFile: Boolean = false,
    submit: (String) -> Unit
) {
    var name by rememberSaveable(originalName) { mutableStateOf(originalName.orEmpty()) }
    val focus = remember { FocusRequester() }
    val valid = validLiveFileName(name)
    val canSubmit = valid && name != originalName && !busy && writable
    val message = error ?: when {
        busy -> "Saving…"
        !writable -> "This folder is currently unavailable for changes."
        name.isNotEmpty() && !valid -> "Use a valid file name up to 255 bytes, with no slashes or surrounding spaces."
        else -> null
    }
    NexoraDialog(
        onDismissRequest = { if (!busy) dismiss() },
        title = { Text(if (originalName != null) "Rename" else if (createFile) "New file" else "New folder") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                val keyboard = LocalSoftwareKeyboardController.current
                val windowInfo = LocalWindowInfo.current
                LaunchedEffect(writable) {
                    if (writable) {
                        snapshotFlow { windowInfo.isWindowFocused }.first { it }
                        withFrameNanos { }
                        focus.requestFocus()
                        withFrameNanos { }
                        keyboard?.show()
                    }
                }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it; onEdit() },
                    label = { Text("Name") },
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                    enabled = !busy && writable,
                    singleLine = true,
                    isError = error != null || (name.isNotEmpty() && !valid),
                    supportingText = message?.let { { Text(it) } },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (canSubmit) submit(name) }),
                )
            }
        },
        dismissButton = { MotionTextButton(onClick = dismiss, enabled = !busy) { Text("Cancel") } },
        confirmButton = {
            PrimaryButton(
                onClick = { submit(name) },
                enabled = canSubmit
            ) { Text(if (originalName == null) "Create" else "Rename") }
        }
    )
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun LiveInfoDialog(
    client: FilesDataSource,
    target: FileTarget,
    location: LiveLocation?,
    ready: Boolean,
    dismiss: () -> Unit,
    onFailure: (LiveFilesFailure) -> Unit,
    onLoaded: (LiveEntry) -> Unit,
    permissions: Boolean = false,
    onChanged: () -> Unit = {},
    copyToClipboard: (String) -> Unit = {},
    openTerminal: () -> Unit = {},
) {
    val reportFailure by rememberUpdatedState(onFailure)
    val reportLoaded by rememberUpdatedState(onLoaded)
    val scope = rememberCoroutineScope()
    val readable = ready && location != null
    var details by remember(client, target, readable) { mutableStateOf<LiveEntry?>(null) }
    var info by remember(client, target, readable) { mutableStateOf<LiveFileAccess?>(null) }
    var issue by remember(client, target, readable) { mutableStateOf<LiveFilesFailure?>(null) }
    var accessIssue by remember(client, target, readable) { mutableStateOf<String?>(null) }
    var recorded by remember(target) { mutableStateOf(false) }
    var measure by remember(target) { mutableStateOf(false) }
    var sizeJobId by remember(target) { mutableStateOf<String?>(null) }
    var scanning by remember(target) { mutableStateOf(false) }
    var cancelSizePending by remember(target) { mutableStateOf(false) }
    var cancelSizeError by remember(target) { mutableStateOf<String?>(null) }
    var measured by remember(target, readable) { mutableStateOf<String?>(null) }
    var tab by rememberSaveable(target.locationId, target.path) { mutableIntStateOf(if (permissions) 1 else 0) }
    var mode by remember(target) { mutableStateOf("") }
    var backupMode by remember(target) { mutableStateOf("") }
    var applying by remember(target) { mutableStateOf(false) }
    var configure by remember(target) { mutableStateOf(false) }
    var reviewAdminDelete by remember(target) { mutableStateOf(false) }
    var recursiveMode by remember(target) { mutableStateOf(false) }
    var recursiveGroup by remember(target) { mutableStateOf(false) }
    var queued by remember(target) { mutableStateOf<String?>(null) }
    var groupChange by remember(target) { mutableStateOf(false) }
    var group by remember(target) { mutableStateOf<Long?>(null) }
    val absolute = location?.absolutePath(target)
    val storageSetup = info?.takeIf {
        target.path.isEmpty() && location?.let { !it.system && !it.isHome && it.mountPath != "/" } == true &&
            it.mountPath == absolute && it.filesystem in setOf("btrfs", "ext2", "ext3", "ext4", "f2fs", "xfs") &&
            !it.canWrite && it.readOnly == false && it.username != null && it.uid != null && it.gid != null && it.mountId != null
    }

    val canReviewAdminDelete = readable && absolute != null && target.path.isNotEmpty() &&
        details?.kind == RemoteEntryKind.File && info?.let {
            !it.protected && !it.canDelete && it.readOnly == false && it.identity != null
        } == true

    LaunchedEffect(client, target, readable) {
        if (!readable) return@LaunchedEffect
        try {
            val result = client.stat(target)
            currentCoroutineContext().ensureActive()
            details = result
            mode = result.permissions
            backupMode = mode
            if (!recorded) {
                recorded = true
                reportLoaded(result)
            }
        } catch (failure: LiveFilesFailure) {
            currentCoroutineContext().ensureActive()
            issue = failure
            reportFailure(failure)
            return@LaunchedEffect
        }
        try {
            info = client.diagnostics(target)
            info?.mode?.let {
                mode = it.toString(8).padStart(4, '0')
                backupMode = mode
            }
        } catch (failure: LiveFilesFailure) {
            currentCoroutineContext().ensureActive()
            accessIssue = fileMessage(failure)
            reportFailure(failure)
        }
    }

    LaunchedEffect(client, target, readable, measure) {
        if (!readable || !measure) return@LaunchedEffect
        try {
            if (client.supportsManagement && target.path.isNotEmpty()) {
                val jobId = try {
                    client.enqueueSize(target).jobId
                } catch (failure: LiveFilesFailure) {
                    if (failure.code !in setOf("helper_required", "unsupported", "protected", "invalid_path")) throw failure
                    null
                }
                if (jobId != null) {
                    sizeJobId = jobId
                    measured = "Calculating on server · See Transfers"
                    while (true) {
                        kotlinx.coroutines.delay(1500)
                        val job = client.sizeJob(jobId)
                        if (job.state in setOf("queued", "running")) {
                            if (job.bytes > 0) measured = "${formatBytes(job.bytes)} scanned"
                            continue
                        }
                        measured = when {
                            job.state == "succeeded" && job.total != null -> formatBytes(job.total)
                            job.state == "cancelled" -> "Calculation cancelled"
                            else -> job.message ?: "Size unavailable"
                        }
                        break
                    }
                    return@LaunchedEffect
                }
            }
            scanning = true
            val result = client.scan(target, query = null, hidden = true)
            measured = if (result.partial) "At least ${formatBytes(result.bytes)} · Partial result" else formatBytes(result.bytes)
        } catch (failure: LiveFilesFailure) {
            measured = fileMessage(failure)
            reportFailure(failure)
        } finally {
            scanning = false
            sizeJobId = null
            measure = false
        }
    }

    fun apply(action: suspend () -> Unit) {
        applying = true
        accessIssue = null
        scope.launch {
            try {
                action()
                val result = client.stat(target)
                details = result
                mode = result.permissions
                backupMode = mode
                info = client.diagnostics(target)
                groupChange = false
                onChanged()
            } catch (failure: LiveFilesFailure) {
                accessIssue = fileMessage(failure)
                reportFailure(failure)
            } finally {
                applying = false
            }
        }
    }

    NexoraBottomSheet(onDismissRequest = { if (!applying) dismiss() }) {
        Column(
            Modifier.fillMaxWidth().heightIn(max = 560.dp).verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(details?.name ?: "Properties", style = MaterialTheme.typography.titleLarge)
            NexoraSegments(listOf("Details", "Permissions"), tab, { tab = it })
            val entry = details
            val failure = issue
            val access = info
            when {
                !ready -> Text("Waiting for the server connection…")
                location == null -> Text("This storage location is unavailable.")
                failure != null -> Text(fileMessage(failure))
                entry == null -> Text("Loading properties…")
                tab == 0 -> {
                    SelectionContainer {
                        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                            Property("Path", absolute.orEmpty(), monospace = true)
                            Property("Type", entry.kind.label)
                            Property("Size", if (entry.directory) measured ?: "Not calculated"
                                else if (entry.sizeKnown) formatBytes(entry.sizeBytes) else "Unavailable")
                            Property("Modified", entry.modifiedMs.takeIf { it > 0 }?.let(::dateLabel) ?: "Unavailable")
                            Property("Owner", access?.owner ?: entry.ownerUid?.toString() ?: "Unavailable")
                            Property("Group", access?.group ?: entry.groupGid?.toString() ?: "Unavailable")
                            if (entry.kind == RemoteEntryKind.Link) Property("Link target", entry.linkTarget ?: "Unavailable")
                        }
                    }
                    if (entry.directory && client.supportsContent) {
                        MotionTextButton(enabled = !measure, onClick = { cancelSizeError = null; measure = true }) {
                            Text(if (measure) "Calculating…" else "Calculate folder size")
                        }
                        val jobId = sizeJobId
                        if (jobId != null || scanning) {
                            MotionTextButton(enabled = !cancelSizePending, onClick = {
                                if (jobId == null) {
                                    measure = false
                                    measured = "Calculation cancelled"
                                } else {
                                    cancelSizePending = true
                                    scope.launch {
                                        try {
                                            client.cancelSize(jobId)
                                        } catch (failure: LiveFilesFailure) {
                                            cancelSizeError = fileMessage(failure)
                                            reportFailure(failure)
                                        } finally {
                                            cancelSizePending = false
                                        }
                                    }
                                }
                            }) { Text("Cancel calculation") }
                        }
                        cancelSizeError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    }
                }
                else -> {
                    val canEdit = access?.canChmod == true && !applying
                    val number = validMode(mode)
                    Property("Account", access?.username?.let { "$it (${access.uid ?: "?"}:${access.gid ?: "?"})" } ?: "Unavailable")
                    Property("Owner", listOfNotNull(access?.owner, entry.ownerUid?.toString()).joinToString(" · ").ifEmpty { "Unavailable" })
                    Property("Group", listOfNotNull(access?.group, entry.groupGid?.toString()).joinToString(" · ").ifEmpty { "Unavailable" })
                    Property("Mount", when (access?.readOnly ?: location.filesystemReadOnly) {
                        true -> "Read-only filesystem"
                        false -> "Read-write filesystem"
                        null -> "Unavailable"
                    })
                    access?.acl?.takeIf { it.isNotBlank() }?.let { Property("ACL", it, monospace = true) }
                    access?.message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    if (accessIssue != null) Text(accessIssue.orEmpty(), color = MaterialTheme.colorScheme.error)
                    if (!canEdit && !applying && mode.isNotEmpty()) {
                        Property("Mode", listOfNotNull(mode, symbolicLinuxMode(mode)).joinToString(" · "), monospace = true)
                    }
                    if ((canEdit || applying) && number != null) {
                        listOf("Owner", "Group", "Others").forEachIndexed { index, name ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                val shift = (2 - index) * 3
                                listOf("Read" to 4, "Write" to 2, "Execute" to 1).forEach { (label, mask) ->
                                    val bit = mask shl shift
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Checkbox(checked = number and bit != 0, enabled = canEdit, onCheckedChange = { checked ->
                                            val result = if (checked) number or bit else number and bit.inv()
                                            mode = result.toString(8).padStart(4, '0')
                                        })
                                        Text(label, style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                        }
                    }
                    if (canEdit || applying) {
                        OutlinedTextField(mode, { if (it.length <= 4) mode = it }, enabled = canEdit,
                            singleLine = true, label = { Text("Octal mode") },
                            isError = number == null && mode.isNotEmpty(),
                            supportingText = { Text(symbolicLinuxMode(mode) ?: "Use three or four digits from 0 to 7.") },
                            modifier = Modifier.fillMaxWidth())
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            MotionTextButton(enabled = canEdit && mode != backupMode, onClick = { mode = backupMode }) { Text("Reset") }
                            PrimaryButton(enabled = canEdit && number != null && mode != backupMode,
                                onClick = {
                                    val requested = requireNotNull(number)
                                    val original = validMode(backupMode) ?: 0
                                    val preserveSpecial = if (mode.length == 3) requested or (original and 0xE00) else requested
                                    apply { client.chmod(target, preserveSpecial) }
                                }) { Text(if (applying) "Applying…" else "Apply changes") }
                        }
                    }
                    if (access?.canChmod == true && client.supportsManagement) {
                        MotionTextButton(enabled = !applying, onClick = { recursiveGroup = false; groupChange = true }) { Text("Change group") }
                        if (entry.directory && target.path.isNotEmpty()) {
                            MotionTextButton(enabled = canEdit && number != null, onClick = { recursiveMode = true }) {
                                Text("Set permissions for folder and contents")
                            }
                        }
                        queued?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    }
                    if (canReviewAdminDelete) {
                        MotionTextButton(onClick = { reviewAdminDelete = true }) { Text("Review administrator deletion") }
                    }
                    if (storageSetup != null) {
                        MotionTextButton(onClick = { configure = true }) { Text("Configure access") }
                    } else if (access?.protected == true || access?.canChmod == false) {
                        MotionTextButton(onClick = { absolute?.let(copyToClipboard); dismiss(); openTerminal() }) {
                            Text("Open in Terminal")
                        }
                        Text("Authenticate with sudo in Terminal for administrator changes.",
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            MotionTextButton(enabled = !applying, onClick = dismiss) { Text("Close") }
        }
    }

    if (reviewAdminDelete && canReviewAdminDelete && absolute != null) {
        NexoraDialog(onDismissRequest = { reviewAdminDelete = false },
            title = { Text("Review permanent deletion") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Property("Target", absolute, monospace = true)
                    Text("This is one file. Permanent deletion cannot be undone. Verify the exact target and authenticate with sudo in Terminal. Check the result there, then return to Files.")
                }
            },
            dismissButton = { MotionTextButton(onClick = { reviewAdminDelete = false }) { Text("Cancel") } },
            confirmButton = { PrimaryButton(onClick = {
                copyToClipboard(absolute)
                dismiss()
                openTerminal()
            }) { Text("Copy path and open Terminal") } })
    }

    if (configure && absolute != null && storageSetup != null) {
        LiveStorageAccessDialog(absolute, requireNotNull(storageSetup.username), requireNotNull(storageSetup.uid),
            requireNotNull(storageSetup.gid), requireNotNull(storageSetup.mountId),
            dismiss = { configure = false }, copy = { command ->
                copyToClipboard(command)
                dismiss()
                openTerminal()
            })
    }
    if (recursiveMode) {
        val folderMode = (validMode(mode) ?: 0) and 511
        var files by remember(target) { mutableStateOf((folderMode and 438).toString(8).padStart(3, '0')) }
        val fileMode = validMode(files)?.takeIf { it <= 511 }
        NexoraDialog(onDismissRequest = { recursiveMode = false },
            title = { Text("Change folder and contents?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Apply mode ${folderMode.toString(8).padStart(3, '0')} to ${target.path} and its subfolders. Existing special bits are preserved.")
                    OutlinedTextField(files, { if (it.length <= 3) files = it }, singleLine = true,
                        label = { Text("File mode (octal)") }, isError = fileMode == null)
                    Text("This may remove access. Changes already applied cannot be undone automatically.")
                }
            },
            dismissButton = { MotionTextButton(onClick = { recursiveMode = false }) { Text("Cancel") } },
            confirmButton = { PrimaryButton(enabled = fileMode != null && !applying, onClick = {
                recursiveMode = false
                apply {
                    client.enqueueRecursiveMode(target, folderMode, requireNotNull(fileMode))
                    queued = "Permission change submitted. Check Transfers for the result."
                }
            }) { Text("Apply to contents") } })
    }
    if (groupChange) {
        val eligible = info?.let { (it.groups + listOfNotNull(it.gid)).distinct().sorted() }.orEmpty()
        NexoraDialog(onDismissRequest = { if (!applying) groupChange = false }, title = { Text("Change group") },
            text = {
                Column(Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState())) {
                    if (details?.directory == true && target.path.isNotEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(recursiveGroup, { recursiveGroup = it }, enabled = !applying)
                            Text("Include all files and subfolders")
                        }
                        if (recursiveGroup) Text("This can change access throughout the folder. Completed changes cannot be rolled back automatically.")
                    }
                    if (eligible.isEmpty()) Text("Linux did not report any groups for this account.")
                    eligible.forEach { id ->
                        val name = when (id) {
                            info?.groupGid -> info?.group
                            info?.gid -> info?.userGroup
                            else -> info?.groupNames?.get(id)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            androidx.compose.material3.RadioButton(selected = group == id, onClick = { group = id })
                            Text(listOfNotNull(name, "GID $id").joinToString(" · "))
                        }
                    }
                }
            },
            dismissButton = { MotionTextButton(enabled = !applying, onClick = { groupChange = false }) { Text("Cancel") } },
            confirmButton = { PrimaryButton(enabled = !applying && group != null && (recursiveGroup || group != info?.groupGid),
                onClick = {
                    val selected = requireNotNull(group)
                    apply {
                        if (recursiveGroup) {
                            client.enqueueRecursiveGroup(target, selected)
                            queued = "Group change submitted. Check Transfers for the result."
                        } else client.changeGroup(target, selected)
                    }
                }) { Text(if (recursiveGroup) "Apply to contents" else "Apply") } })
    }
}

@Composable
private fun LiveStorageAccessDialog(path: String, username: String, uid: Long, gid: Long, mountId: Long,
                                    dismiss: () -> Unit, copy: (String) -> Unit) {
    var folder by rememberSaveable { mutableStateOf("Files") }
    var reviewed by rememberSaveable { mutableStateOf(false) }
    val target = path.trimEnd('/') + "/" + folder
    val valid = validLiveFileName(folder) && !folder.startsWith(".") && SftpPathPolicy.allowed(target)
    fun quote(value: String) = "'" + value.replace("'", "'\"'\"'") + "'"
    val command = "sudo -- /usr/local/bin/nexora-files-storage-access -- ${quote(path)} " +
        "$mountId ${quote(username)} $uid $gid ${quote(folder)}"
    NexoraDialog(onDismissRequest = dismiss, title = { Text("Configure access") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Create a private folder on this volume for the paired SSH account.")
            OutlinedTextField(folder, { folder = it; reviewed = false }, label = { Text("New folder name") }, singleLine = true,
                isError = folder.isNotEmpty() && !valid, modifier = Modifier.fillMaxWidth())
            if (valid) {
                Property("Target", target, monospace = true)
                Property("Account", "$username ($uid:$gid)")
                Property("Mode", "0700")
                Text("Paste the copied command into Terminal, authenticate with sudo, then refresh Files.")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(reviewed, { reviewed = it })
                    Text("I reviewed the target and permissions")
                }
            }
        }
    }, dismissButton = { MotionTextButton(onClick = dismiss) { Text("Cancel") } },
        confirmButton = { PrimaryButton(enabled = valid && reviewed, onClick = { copy(command); dismiss() }) { Text("Copy and open Terminal") } })
}

@Composable
private fun Property(label: String, value: String, monospace: Boolean = false) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(0.3f))
        Text(value, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(0.7f),
            fontFamily = FontFamily.Monospace.takeIf { monospace })
    }
}

private fun validMode(value: String): Int? =
    value.takeIf { it.length in 3..4 && it.all { digit -> digit in '0'..'7' } }?.toInt(8)

internal fun symbolicLinuxMode(value: String): String? {
    if (value.length !in 1..4 || value.any { it !in '0'..'7' }) return null
    val mode = value.toInt(8)
    return buildString(9) {
        for (group in 2 downTo 0) {
            val permissions = (mode shr (group * 3)) and 7
            append(if (permissions and 4 != 0) 'r' else '-')
            append(if (permissions and 2 != 0) 'w' else '-')
            val execute = permissions and 1 != 0
            val special = mode and (1 shl (group + 9)) != 0
            append(when {
                special && group == 0 -> if (execute) 't' else 'T'
                special -> if (execute) 's' else 'S'
                execute -> 'x'
                else -> '-'
            })
        }
    }
}

@Composable
internal fun LiveBatchModeDialog(count: Int, busy: Boolean, dismiss: () -> Unit, submit: (Int) -> Unit) {
    var mode by rememberSaveable { mutableStateOf("") }
    val value = mode.takeIf { it.length == 3 && it.all { digit -> digit in '0'..'7' } }?.toInt(8)
    NexoraDialog(onDismissRequest = { if (!busy) dismiss() }, title = { Text("Change permissions for $count items") },
        text = {
            OutlinedTextField(mode, { if (it.length <= 3) mode = it }, enabled = !busy,
                label = { Text("Octal mode") }, singleLine = true,
                supportingText = { Text("Each selected item is checked separately. Special bits and folder contents are preserved.") })
        }, dismissButton = { MotionTextButton(enabled = !busy, onClick = dismiss) { Text("Cancel") } },
        confirmButton = { PrimaryButton(enabled = !busy && value != null,
            onClick = { submit(requireNotNull(value)) }) { Text(if (busy) "Applying…" else "Apply") } })
}
