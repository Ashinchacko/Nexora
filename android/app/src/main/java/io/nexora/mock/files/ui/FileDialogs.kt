package io.nexora.mock.files.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.files.data.*

internal enum class FileDialog(val title:String) { Folder("New folder"), File("New file"), Rename("Rename item"), Upload("Simulate upload"), Delete("Delete selected items?"), Move("Move to folder"), Properties("Properties") }
@Composable internal fun OperationDialog(type:FileDialog,paths:List<String>,folder:String,state:FilesState,repo:FilesRepository,close:()->Unit,done:(String)->Unit) {
    val first=paths.firstOrNull()?.let(state::entry)
    if(type==FileDialog.Properties) {
        if(first!=null) Permissions(first,state,close,{o,g,m->repo.updateMetadata(first.path,o,g,m)},done) else LaunchedEffect(Unit){close()};return
    }
    var name by rememberSaveable {mutableStateOf(when(type){FileDialog.Rename->first?.name.orEmpty();FileDialog.Upload->"sample-upload.bin";else->""})}
    var content by rememberSaveable{mutableStateOf("")};var size by rememberSaveable{mutableStateOf("8")};var interrupt by rememberSaveable{mutableStateOf(false)};var error by rememberSaveable{mutableStateOf("")};var target by rememberSaveable{mutableStateOf(folder)}
    val isName=type in listOf(FileDialog.Folder,FileDialog.File,FileDialog.Upload,FileDialog.Rename)
    fun submit() {
        val res=when(type){FileDialog.Folder->repo.createFolder(folder,name);FileDialog.File->repo.createFile(folder,name,content);FileDialog.Rename->repo.rename(paths.first(),name);FileDialog.Upload->{val mib=size.toLongOrNull();if(mib==null||mib !in 0..10240)FileResult(false,"Enter a sample size from 0 to 10240 MiB")else repo.enqueueUpload(folder,name,mib*1048576,if(interrupt)50 else null)};FileDialog.Delete->repo.delete(paths);FileDialog.Move->repo.move(paths,target);FileDialog.Properties->return}
        if(res.success) done(res.message) else error=res.message
    }
    NexoraDialog(onDismissRequest=close,title={Text(type.title)},text={ Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement=Arrangement.spacedBy(9.dp)) {
        when(type) {
            FileDialog.Delete->{Text("This removes ${paths.size} selected ${if(paths.size==1) "item" else "items"} and any contents from this profile’s virtual filesystem. This cannot be undone.");paths.take(5).forEach{Text(it,style=MaterialTheme.typography.bodySmall)}}
            FileDialog.Move->{Text("Destination: $target",style=MaterialTheme.typography.titleSmall);if(target!="/") MotionTextButton(onClick={target=VirtualPaths.parent(target);error=""}){Text("↑  Parent folder")};state.children(target).filter{it.directory && paths.none { source->VirtualPaths.contains(source,it.path) }}.sortedBy{it.name.lowercase()}.forEach{file->MotionTextButton(onClick={target=file.path;error=""}){Glyph(Mark.Folder);Spacer(Modifier.width(8.dp));Text(file.name)}}}
            FileDialog.Upload->Text("Create a virtual sample in $folder. No device file is accessed.",style=MaterialTheme.typography.bodySmall)
            else->Text(if(type==FileDialog.Rename) first?.path.orEmpty() else "In $folder",style=MaterialTheme.typography.bodySmall)
        }
        if(isName) OutlinedTextField(name,{name=it;error=""},Modifier.fillMaxWidth(),singleLine=true,label={Text("Name")},placeholder={Text(if(type==FileDialog.File) "notes.txt" else "Item name")})
        if(type==FileDialog.File) OutlinedTextField(content,{content=it;error=""},Modifier.fillMaxWidth(),label={Text("Text (optional)")},maxLines=5)
        if(type==FileDialog.Upload) {OutlinedTextField(size,{size=it;error=""},Modifier.fillMaxWidth(),singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),label={Text("Sample size (MiB)")});Row(verticalAlignment=Alignment.CenterVertically){Checkbox(checked=interrupt,onCheckedChange={interrupt=it});Text("Simulate an interruption at 50%",style=MaterialTheme.typography.bodySmall)}}
        if(error.isNotBlank()) Text(error,color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)
    } },confirmButton={MotionTextButton(enabled=!isName||name.isNotBlank(),onClick=::submit){Text(when(type){FileDialog.Upload->"Queue upload";FileDialog.Delete->"Delete";FileDialog.Move->"Move here";FileDialog.Rename->"Rename";else->"Create"})}},dismissButton={MotionTextButton(onClick=close){Text("Cancel")}})
}
