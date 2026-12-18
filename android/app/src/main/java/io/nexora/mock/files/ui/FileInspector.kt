package io.nexora.mock.files.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.nexora.mock.design.MotionDestination
import io.nexora.mock.design.MotionOutlinedButton
import io.nexora.mock.design.MotionProgress
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.NexoraMotion
import io.nexora.mock.design.PrimaryButton
import io.nexora.mock.design.ShadedCard
import io.nexora.mock.design.formatBytes
import io.nexora.mock.design.rememberNexoraHaptics
import io.nexora.mock.files.data.*

@Composable internal fun FilePreview(file:VirtualFile,repository:FilesRepository,properties:()->Unit,download:()->Unit,message:(String)->Unit) {
    var editing by rememberSaveable(file.path) { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal=16.dp,vertical=8.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) { TypeIcon(file);Column { Kicker("${file.kind.name} preview");Text(file.name,style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.SemiBold) } }
        Text(file.path,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        if(file.kind==FileKind.Image) {SampleImage(file);Text("Local sample illustration · no original bytes are loaded",style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)}
        if(file.editable) {
            ShadedCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp)) { Column(Modifier.padding(14.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) { Kicker("Text preview"); SelectionContainer { Text(highlight(file.text.orEmpty()),style=MaterialTheme.typography.bodySmall.copy(fontFamily=FontFamily.Monospace)) } } }
            PrimaryButton(onClick={editing=true}) { Text("Edit text") }
        } else if(file.kind!=FileKind.Image) {
            val caption=when(file.kind){FileKind.Archive->"Archive manifest"; FileKind.Media->"Media information"; else->"Binary file"}
            SectionLabel(caption); Text("This virtual file contains sample metadata only.",style=MaterialTheme.typography.bodySmall)
        }
        ShadedCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) { Column(Modifier.fillMaxWidth().padding(14.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
            Detail("Size",formatBytes(file.sizeBytes));Detail("Modified",dateLabel(file.modifiedAt));Detail("Ownership","${file.owner}:${file.group}");Detail("Permissions","${file.mode} · ${file.symbolicMode}")
            file.metadata.forEach { (key,value)->Detail(key.replaceFirstChar { it.uppercase() },value) }
        } }
        Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)) { MotionOutlinedButton(onClick=properties){Text("Properties")};MotionOutlinedButton(onClick=download){Text("Download sample")} }
        Spacer(Modifier.height(16.dp))
    }
    if(editing) TextEditor(file,{editing=false},{value->repository.saveText(file.path,value)},message)
}
@Composable private fun highlight(content:String):AnnotatedString {
    val scheme=MaterialTheme.colorScheme
    return remember(content,scheme) { buildAnnotatedString {
        content.split('\n').forEachIndexed { i,line -> if(i>0) append('\n'); when {
            line.trimStart().startsWith('#') -> withStyle(SpanStyle(color=scheme.tertiary)) { append(line) }
            line.contains(' ') && !line.startsWith(' ') -> {withStyle(SpanStyle(color=scheme.primary)) {append(line.substringBefore(' '))};append(" "+line.substringAfter(' '))}
            else->append(line)
        } }
    } }
}
@Composable internal fun Detail(label:String,value:String) { Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(10.dp)) { Text(label,Modifier.weight(.38f),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant);Text(value,Modifier.weight(.62f),style=MaterialTheme.typography.bodySmall) } }
@Composable private fun TextEditor(file:VirtualFile,close:()->Unit,save:(String)->FileResult,message:(String)->Unit) {
    var draft by rememberSaveable(file.path) { mutableStateOf(file.text.orEmpty()) }; var discard by rememberSaveable {mutableStateOf(false)};var error by remember { mutableStateOf("") }
    val leave = { if(draft!=file.text.orEmpty()) discard=true else close() }
    Dialog(onDismissRequest=leave,properties=DialogProperties(usePlatformDefaultWidth=false,dismissOnClickOutside=false)) {
        Surface(Modifier.fillMaxSize(),color=MaterialTheme.colorScheme.background) { Column(Modifier.fillMaxSize().imePadding().padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            Kicker("Text editor");Text(file.name,style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.SemiBold);Text(if(draft==file.text.orEmpty()) "No unsaved changes" else "Unsaved changes",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedTextField(draft,{draft=it;error=""},Modifier.weight(1f).fillMaxWidth(),label={Text("File contents")},textStyle=MaterialTheme.typography.bodyMedium.copy(fontFamily=FontFamily.Monospace))
            if(error.isNotEmpty()) Text(error,color=MaterialTheme.colorScheme.error)
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.End) { MotionTextButton(onClick=leave){Text("Cancel")};PrimaryButton(onClick={val result=save(draft);if(result.success){close();message(result.message)}else error=result.message}) {Text("Save")} }
        } }
    }
    if(discard) NexoraDialog(onDismissRequest={discard=false},title={Text("Discard changes?")},text={Text("Your edits to ${file.name} have not been saved.")},confirmButton={MotionTextButton(onClick={discard=false;close()}){Text("Discard")}},dismissButton={MotionTextButton(onClick={discard=false}){Text("Keep editing")}})
}
@Composable internal fun Permissions(file:VirtualFile,state:FilesState,close:()->Unit,save:(String,String,String)->FileResult,notify:(String)->Unit) {
    var owner by rememberSaveable(file.path){mutableStateOf(file.owner)};var group by rememberSaveable(file.path){mutableStateOf(file.group)};var mode by rememberSaveable(file.path){mutableStateOf(file.mode)};var error by remember {mutableStateOf("")}
    NexoraDialog(onDismissRequest=close,title={Text("Properties")},text={Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(7.dp)) {
        Text(file.name,fontWeight=FontWeight.SemiBold);Text(file.path,style=MaterialTheme.typography.bodySmall);Detail("Type",file.kind.name);Detail(if(file.directory)"Items" else "Size",if(file.directory)state.children(file.path).size.toString() else formatBytes(file.sizeBytes));Detail("Modified",dateLabel(file.modifiedAt));file.metadata.forEach{(k,v)->Detail(k,v)};HorizontalDivider();Kicker("Virtual permissions")
        OutlinedTextField(owner,{owner=it},singleLine=true,label={Text("Owner")});OutlinedTextField(group,{group=it},singleLine=true,label={Text("Group")});OutlinedTextField(mode,{mode=it},singleLine=true,label={Text("Mode")},supportingText={Text("Octal (755) or symbolic (rwxr-xr-x)")});if(error.isNotBlank())Text(error,color=MaterialTheme.colorScheme.error)
    }},confirmButton={MotionTextButton(onClick={val result=save(owner,group,mode);if(result.success){close();notify(result.message)}else error=result.message}) {Text("Save")}},dismissButton={MotionTextButton(onClick=close){Text("Cancel")}})
}
@Composable internal fun Transfers(state: FilesState, repo: FilesRepository, notify: (String) -> Unit) {
    val (active, history) = remember(state.transfers) {
        state.transfers.asReversed().partition { it.status == TransferStatus.Queued || it.status == TransferStatus.Running }
    }
    val activeIds = active.map { it.id }.toSet()
    val completedIds = history.filter { it.status == TransferStatus.Completed }.map { it.id }.toSet()
    var previouslyActive by remember { mutableStateOf(activeIds) }
    val haptic = rememberNexoraHaptics()
    LaunchedEffect(activeIds, completedIds) {
        if (previouslyActive.any { it in completedIds }) haptic(HapticFeedbackType.Confirm)
        previouslyActive = activeIds
    }

    LazyColumn(
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item(key = "transfer-disclosure") {
            Text("Simulated locally. No device files are read or exported.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        listOf("Active" to active, "History" to history).forEach { (title, transfers) ->
            item(key = "section:$title") { SectionLabel(title, transfers.size, Modifier.animateItem(NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement, NexoraMotion.spec(NexoraMotion.Fast))) }
            if (transfers.isEmpty()) {
                item(key = "empty:$title") {
                    val message = if (title == "Active") {
                        "Nothing transferring. Queue an upload from a folder or download a selected item."
                    } else "Finished and interrupted transfers appear here."
                    EmptyNote(message, Modifier.animateItem(NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement, NexoraMotion.spec(NexoraMotion.Fast)))
                }
            }
            items(transfers, key = { "transfer:${it.id}" }) { transfer ->
                ShadedCard(Modifier.animateItem(NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement, NexoraMotion.spec(NexoraMotion.Fast)).fillMaxWidth(), shape = RoundedCornerShape(14.dp)) {
                    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        MotionDestination(transfer.status, direction = 0, duration = NexoraMotion.Fast) {
                            Kicker("${transfer.direction.name} · ${transfer.status.name}")
                        }
                        Text(transfer.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        val location = if (transfer.direction == TransferDirection.Upload) "To ${transfer.destination}"
                        else "From ${transfer.sourcePaths.joinToString(", ")}"
                        Text(location, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        val progress = transfer.progress.coerceIn(0f, 1f)
                        val percent = if (transfer.status == TransferStatus.Completed) 100 else (progress * 100).toInt().coerceAtMost(99)
                        MotionProgress(progress, modifier = Modifier.fillMaxWidth())
                        Text(
                            "$percent% · ${formatBytes(transfer.transferredBytes)} / ${formatBytes(transfer.sizeBytes)}",
                            style = MaterialTheme.typography.bodySmall
                        )
                        if (transfer.status == TransferStatus.Running) {
                            Text("${formatBytes(transfer.speedBytesPerSecond)}/s · ${transfer.remainingSeconds ?: 0}s remaining",
                                style = MaterialTheme.typography.bodySmall)
                        }
                        transfer.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                        when (transfer.status) {
                            TransferStatus.Queued, TransferStatus.Running ->
                                MotionTextButton(onClick = { notify(repo.cancelTransfer(transfer.id).message) }) { Text("Cancel transfer") }
                            TransferStatus.Failed, TransferStatus.Cancelled ->
                                MotionTextButton(onClick = { notify(repo.retryTransfer(transfer.id).message) }) { Text("Retry") }
                            TransferStatus.Completed -> Unit
                        }
                    }
                }
            }
        }
    }
}
