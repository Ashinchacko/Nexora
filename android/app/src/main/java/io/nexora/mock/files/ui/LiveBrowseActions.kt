package io.nexora.mock.files.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.NexoraSearchBar

@Composable
internal fun LiveFolderSearch(query: String, onQueryChange: (String) -> Unit) {
    NexoraSearchBar(query, onQueryChange, Modifier.padding(horizontal = 12.dp), prompt = "Search this folder")
}

@Composable
internal fun LivePathDialog(
    initialPath: String,
    issue: String?,
    dismiss: () -> Unit,
    navigate: (String) -> Unit,
) {
    var path by rememberSaveable(initialPath) { mutableStateOf(initialPath) }
    var attempted by rememberSaveable(initialPath) { mutableStateOf(false) }
    val valid = path.startsWith('/') && path.length <= 2048
    val error = when {
        !valid && attempted -> "Enter an absolute server path starting with /."
        attempted -> issue
        else -> null
    }
    val go = {
        attempted = true
        if (valid) navigate(path)
    }
    NexoraDialog(
        onDismissRequest = dismiss,
        title = { Text("Go to folder") },
        text = {
            OutlinedTextField(
                value = path,
                onValueChange = { path = it; attempted = false },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Absolute path") },
                singleLine = true,
                isError = error != null,
                supportingText = error?.let { { Text(it) } },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { go() }),
            )
        },
        dismissButton = { MotionTextButton(onClick = dismiss) { Text("Cancel") } },
        confirmButton = { MotionTextButton(onClick = go) { Text("Open folder") } },
    )
}

@Composable
internal fun LiveSelectionToolbar(
    count: Int,
    canDownload: Boolean,
    selectAll: () -> Unit,
    deselectAll: () -> Unit,
    download: () -> Unit,
    copy: (() -> Unit)? = null,
    cut: (() -> Unit)? = null,
    delete: (() -> Unit)? = null,
    permissions: (() -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        MotionTextButton(onClick = selectAll) { Text("Select all") }
        MotionTextButton(onClick = deselectAll) { Text("Deselect all") }
        if (copy != null) MotionTextButton(onClick = copy) { Text("Copy") }
        if (cut != null) MotionTextButton(onClick = cut) { Text("Cut") }
        if (canDownload) MotionTextButton(onClick = download) { Text("Download") }
        if (permissions != null) MotionTextButton(onClick = permissions) { Text("Permissions") }
        if (delete != null) MotionTextButton(onClick = delete) { Text("Delete", color = MaterialTheme.colorScheme.error) }
    }
}

@Composable
internal fun LiveConflictDialog(
    name: String, dismiss: () -> Unit, allowReplace: Boolean = true,
    resolve: (io.nexora.mock.files.live.FileConflict) -> Unit,
) {
    NexoraDialog(onDismissRequest = dismiss, title = { Text("File name conflict") }, text = {
        Text("The destination already contains $name. Choose what to do with this item.")
    }, dismissButton = { MotionTextButton(onClick = dismiss) { Text("Cancel") } }, confirmButton = {
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            if (allowReplace) MotionTextButton(onClick = { resolve(io.nexora.mock.files.live.FileConflict.Replace) }) { Text("Replace") }
            MotionTextButton(onClick = { resolve(io.nexora.mock.files.live.FileConflict.KeepBoth) }) { Text("Keep both") }
            MotionTextButton(onClick = { resolve(io.nexora.mock.files.live.FileConflict.Skip) }) { Text("Skip") }
        }
    })
}

@Composable
internal fun LiveDeleteDialog(names: List<String>, busy: Boolean, dismiss: () -> Unit, confirm: () -> Unit) {
    NexoraDialog(onDismissRequest = { if (!busy) dismiss() }, title = { Text("Permanently delete ${names.size} item(s)?") },
        text = {
            Text(names.take(8).joinToString("\n") +
                if (names.size > 8) "\n… and ${names.size - 8} more" else "")
        }, dismissButton = { MotionTextButton(enabled = !busy, onClick = dismiss) { Text("Cancel") } },
        confirmButton = { MotionTextButton(enabled = !busy, onClick = confirm) {
            Text(if (busy) "Deleting…" else "Delete permanently", color = MaterialTheme.colorScheme.error)
        } })
}
