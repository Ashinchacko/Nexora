package io.nexora.mock.files.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.nexora.mock.design.LocalNexoraMotionEnabled
import io.nexora.mock.design.MotionDestination
import io.nexora.mock.design.MotionFloatingActionButton
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.NexoraMotion
import io.nexora.mock.design.NexoraSearchBar
import io.nexora.mock.design.ShadedCard
import io.nexora.mock.design.rememberNexoraHaptics
import io.nexora.mock.files.data.*
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Mount once above the navigation host: transfers continue on other tabs, but not in the background. */
@Composable internal fun FilesTransferClock(repository:FilesRepository) {
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(repository, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            repository.state.map { state ->
                state.transfers.any { it.status == TransferStatus.Queued || it.status == TransferStatus.Running }
            }.distinctUntilChanged().collectLatest { active ->
                if (active) while (true) {
                    delay(1000)
                    withContext(Dispatchers.IO) { repository.advance() }
                }
            }
        }
    }
}
private const val HOME="files-home"
private const val TRANSFERS="transfer-center"
private enum class Order { Name,Size,Date,Type }

/** Present inside the profile's saveable navigation scope; repository identity is supplied by the shell. */
@Composable internal fun FilesScreen(repository:FilesRepository,serverName:String,modifier:Modifier=Modifier) {
    val state by repository.state.collectAsStateWithLifecycle()
    val snackbar=remember { SnackbarHostState() };val scope=rememberCoroutineScope()
    fun notice(text:String){scope.launch {snackbar.currentSnackbarData?.dismiss();snackbar.showSnackbar(text)} }
    var direction by remember { mutableIntStateOf(1) }
    val haptic = rememberNexoraHaptics()
    val locationState = rememberSaveableStateHolder()
    var history by rememberSaveable {mutableStateOf(arrayListOf(HOME))};val here=history.last();val item=if(here.startsWith('/'))state.entry(here) else null
    val directory=item?.directory==true;val folder=if(directory)here else item?.parentPath ?: if(state.entry("/home/alex")!=null)"/home/alex" else "/"
    var selected by rememberSaveable {mutableStateOf(arrayListOf<String>())};var clipboard by rememberSaveable {mutableStateOf(arrayListOf<String>())};var cut by rememberSaveable{mutableStateOf(false)}
    var dialog by rememberSaveable {mutableStateOf<FileDialog?>(null)};var subjects by rememberSaveable {mutableStateOf(arrayListOf<String>())}
    var grid by rememberSaveable{mutableStateOf(false)};var order by rememberSaveable{mutableStateOf(Order.Name)};var hidden by rememberSaveable{mutableStateOf(false)};var descending by rememberSaveable{mutableStateOf(false)};var foldersFirst by rememberSaveable{mutableStateOf(true)}
    var query by rememberSaveable{mutableStateOf("")};var searching by rememberSaveable{mutableStateOf(false)};var sortDialog by rememberSaveable{mutableStateOf(false)};var options by remember {mutableStateOf(false)};var addMenu by remember {mutableStateOf(false)};var bulk by remember {mutableStateOf(false)};var revision by remember {mutableIntStateOf(0)}
    fun reset(){selected=arrayListOf();query="";searching=false;options=false;bulk=false;addMenu=false}
    fun replaceHistory(next: ArrayList<String>) {
        (history.toSet() - next.toSet()).forEach(locationState::removeState)
        history = next
    }
    fun go(dest:String){
        if(dest.startsWith('/')) {val result=repository.open(dest);if(!result.success){notice(result.message);return}}
        reset()
        if (here != dest) {
            val opensAncestor = here.startsWith('/') && dest.startsWith('/') && VirtualPaths.contains(dest, here)
            direction = if (dest == HOME || opensAncestor) -1 else 1
            replaceHistory(if (dest == HOME) arrayListOf(HOME)
            else ArrayList((history + dest).let { if (it.size <= 48) it else listOf(HOME) + it.takeLast(47) }))
        }
    }
    fun back(){when{selected.isNotEmpty()->selected=arrayListOf();searching->{searching=false;query=""};history.size>1->{direction=-1;replaceHistory(ArrayList(history.dropLast(1)));reset()}}}
    BackHandler(enabled=selected.isNotEmpty()||searching||history.size>1){back()}
    LaunchedEffect(here,item==null){if(here.startsWith('/')&&item==null){direction=-1;replaceHistory(arrayListOf(HOME));reset();notice("That virtual item no longer exists")}}
    fun toggle(path:String){if(path!="/")selected=ArrayList(if(path in selected)selected-path else selected+path)}
    var dialogFolder by rememberSaveable { mutableStateOf("/") }
    fun prompt(type:FileDialog,paths:List<String> = emptyList()){subjects=ArrayList(paths);dialogFolder=folder;dialog=type}
    fun action(act:EntryAction,paths:List<String>){when(act){
        EntryAction.Select->{val parent=VirtualPaths.parent(paths.first());if(here!=parent)go(parent);toggle(paths.first())}
        EntryAction.Favorite->notice(repository.toggleFavorite(paths.first()).message)
        EntryAction.Copy,EntryAction.Cut->{clipboard=ArrayList(paths);cut=act==EntryAction.Cut;selected=arrayListOf();notice("${paths.size} selected · browse to a destination folder and paste")}
        EntryAction.Rename->prompt(FileDialog.Rename,paths);EntryAction.Delete->prompt(FileDialog.Delete,paths);EntryAction.Move->prompt(FileDialog.Move,paths);EntryAction.Properties->prompt(FileDialog.Properties,paths)
        EntryAction.Download->{val result=repository.enqueueDownload(paths);if(result.success)go(TRANSFERS);notice(result.message)}
    }}
    val visible=remember(state.entries,here,query,hidden,order,descending,foldersFirst,revision){
        if(!directory) emptyList() else {
            val cmp=when(order){Order.Name->compareBy<VirtualFile>{it.name.lowercase(Locale.ROOT)};Order.Size->compareBy{it.sizeBytes};Order.Date->compareBy{it.modifiedAt};Order.Type->compareBy{it.kind.name}}
            val byOrder=(if(descending)cmp.reversed() else cmp).thenBy{it.name.lowercase(Locale.ROOT)}
            state.children(here).filter{(hidden||!it.name.startsWith('.')) && it.name.contains(query.trim(),true)}.sortedWith(if(foldersFirst)compareByDescending<VirtualFile>{it.directory}.then(byOrder) else byOrder)
        }
    }
    Box(modifier){ Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start=if(here==HOME)16.dp else 4.dp,end=4.dp,top=4.dp,bottom=4.dp),verticalAlignment=Alignment.CenterVertically) {
            if(here!=HOME) Tool(Mark.Back,"Back in Files",::back)
            Text(if(here==TRANSFERS)"Transfers" else "Files",style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.SemiBold,modifier=Modifier.weight(1f).semantics{heading()})
            if(directory) Tool(Mark.Search,"Search this folder",{searching=!searching;if(!searching)query=""})
            if(here!=TRANSFERS) Tool(Mark.Transfer,"View transfers",{go(TRANSFERS)})
            if(directory) Box { Tool(Mark.More,"Folder options",{options=true});DropdownMenu(expanded=options,onDismissRequest={options=false}) {
                fun run(action:()->Unit){options=false;action()}
                DropdownMenuItem(text={Text("Sort & display")},onClick={run{sortDialog=true}})
                DropdownMenuItem(text={Text(if(hidden)"Hide hidden files" else "Show hidden files")},onClick={run{hidden=!hidden}})
                DropdownMenuItem(text={Text("Select all visible")},enabled=visible.isNotEmpty(),onClick={run{selected=ArrayList(visible.map{it.path})}})
                DropdownMenuItem(text={Text("Refresh folder")},onClick={run{revision++;notice("Refreshed · ${repository.state.value.children(here).size} items in $here")}})
                DropdownMenuItem(text={Text("Folder properties")},onClick={run{prompt(FileDialog.Properties,listOf(here))}})
            } }
        }
        MotionDestination(here, direction, modifier = Modifier.weight(1f).fillMaxWidth()) {
            locationState.SaveableStateProvider(here) {
                when {
                    here == HOME -> BrowserHome(serverName, state, ::go, ::action)
                    here == TRANSFERS -> Transfers(state, repository, ::notice)
                    item != null && !item.directory -> FilePreview(
                        item, repository, { prompt(FileDialog.Properties, listOf(here)) },
                        { action(EntryAction.Download, listOf(here)) }, ::notice
                    )
                    directory -> Column(Modifier.fillMaxSize()) {
                        Crumbs(here, ::go, { go(HOME) }, here in state.favorites) {
                            notice(repository.toggleFavorite(here).message)
                        }
                        val sectionModifier = if (LocalNexoraMotionEnabled.current) {
                            Modifier.animateContentSize(NexoraMotion.spec())
                        } else Modifier
                        MotionDestination(searching, direction = 0, modifier = sectionModifier) {
                            if (searching) {
                                NexoraSearchBar(
                                    query, { query = it }, Modifier.padding(horizontal = 12.dp, vertical = 3.dp),
                                    prompt = "Search this folder",
                                    trailingIcon = { Tool(Mark.Close, "Close search", { query = ""; searching = false }) }
                                )
                            }
                        }
                        MotionDestination(clipboard.isNotEmpty(), direction = 0, modifier = sectionModifier) {
                            if (clipboard.isNotEmpty()) {
                                ShadedCard(
                                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 3.dp),
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Row(Modifier.padding(start = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            "${if (cut) "Cut" else "Copied"} · ${clipboard.size}",
                                            Modifier.weight(1f), style = MaterialTheme.typography.labelLarge
                                        )
                                        MotionTextButton(onClick = {
                                            val result = if (cut) repository.move(clipboard, here) else repository.copy(clipboard, here)
                                            if (result.success) {
                                                clipboard = arrayListOf()
                                                haptic(HapticFeedbackType.Confirm)
                                            }
                                            notice(result.message)
                                        }) { Text("Paste here") }
                                        Tool(Mark.Close, "Clear clipboard", { clipboard = arrayListOf() })
                                    }
                                }
                            }
                        }
                        val selecting = selected.isNotEmpty()
                        MotionDestination(selecting, direction = 0, duration = NexoraMotion.Fast) {
                            Row(
                                Modifier.fillMaxWidth().padding(start = 14.dp, end = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (selecting) {
                                    Text("${selected.size} selected", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                                    Tool(Mark.Close, "Clear selection", { selected = arrayListOf() })
                                    Box {
                                        Tool(Mark.More, "Selection actions", { bulk = true })
                                        DropdownMenu(bulk, { bulk = false }) {
                                            EntryAction.entries.filter {
                                                it != EntryAction.Select &&
                                                    (selected.size == 1 || it !in listOf(EntryAction.Rename, EntryAction.Properties, EntryAction.Favorite))
                                            }.forEach { entry ->
                                                val label = if (entry == EntryAction.Favorite && selected.firstOrNull() in state.favorites) {
                                                    "Remove from favorites"
                                                } else entry.label
                                                DropdownMenuItem(text = { Text(label) }, onClick = { bulk = false; action(entry, selected) })
                                            }
                                        }
                                    }
                                } else {
                                    Text(
                                        "${visible.size} ${if (visible.size == 1) "item" else "items"}",
                                        Modifier.weight(1f), style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    MotionTextButton(onClick = { sortDialog = true }) { Text("${order.name} ${if (descending) "↓" else "↑"}") }
                                    if (here != "/") Tool(Mark.Up, "Parent folder", { go(VirtualPaths.parent(here)) })
                                    Tool(if (grid) Mark.ListView else Mark.Grid, if (grid) "Switch to list" else "Switch to grid", { grid = !grid })
                                }
                            }
                        }
                        DirectoryList(visible, state, grid, selected, ::go, ::toggle, ::action)
                    }
                }
            }
        }
    }
    if ((here == HOME || directory) && selected.isEmpty()) {
        Box(Modifier.align(Alignment.BottomEnd).padding(16.dp)) {
            MotionFloatingActionButton(
                onClick = { addMenu = true }, shape = RoundedCornerShape(17.dp),
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.semantics { contentDescription = "Add file, folder or upload" }
            ) { Glyph(Mark.Plus) }
            DropdownMenu(addMenu, { addMenu = false }) {
                listOf(FileDialog.Folder, FileDialog.File, FileDialog.Upload).forEach { type ->
                    DropdownMenuItem(text = { Text(type.title) }, onClick = {
                        addMenu = false
                        if (here == HOME) go(folder)
                        prompt(type)
                    })
                }
            }
        }
    }
    SnackbarHost(snackbar,modifier=Modifier.align(Alignment.BottomCenter))
    }
    if(sortDialog)NexoraDialog(onDismissRequest={sortDialog=false},title={Text("Sort & display")},text={Column(Modifier.verticalScroll(rememberScrollState())){Order.entries.forEach{o->MotionTextButton(onClick={order=o}){Text("${if(order==o)"✓  " else "     "}${o.name}")}};HorizontalDivider();Row(verticalAlignment=Alignment.CenterVertically){Checkbox(descending,{descending=it});Text("Descending")};Row(verticalAlignment=Alignment.CenterVertically){Checkbox(foldersFirst,{foldersFirst=it});Text("Folders first")}}},confirmButton={MotionTextButton(onClick={sortDialog=false}){Text("Done")}})
    dialog?.let { type ->
        if (state.entry(dialogFolder)?.directory != true || subjects.any { state.entry(it) == null }) LaunchedEffect(type, dialogFolder) { dialog = null; notice("Storage location unavailable") }
        else key(type, subjects, dialogFolder) { OperationDialog(type,subjects,dialogFolder,state,repository,{dialog=null},{message->dialog=null;selected=arrayListOf();if(type==FileDialog.Upload)go(TRANSFERS);notice(message)}) }
    }
}
