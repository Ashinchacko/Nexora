package io.nexora.mock.files.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraMotion
import io.nexora.mock.design.ShadedCard
import io.nexora.mock.design.formatBytes
import io.nexora.mock.design.motionPress
import io.nexora.mock.design.rememberNexoraHaptics
import io.nexora.mock.design.shadedSurface
import io.nexora.mock.files.data.*

internal enum class EntryAction(val label:String) { Select("Select"), Favorite("Add to favorites"), Rename("Rename"), Copy("Copy"), Cut("Cut"), Move("Move to…"), Download("Download sample"), Properties("Properties & permissions"), Delete("Delete…") }

@Composable internal fun BrowserHome(server: String, state: FilesState, open: (String)->Unit, action: (EntryAction,List<String>)->Unit) {
    val shortcuts = listOf("Home" to "/home/alex", "Documents" to "/home/alex/Documents", "Pictures" to "/home/alex/Pictures", "Downloads" to "/home/alex/Downloads", "Config" to "/etc", "Logs" to "/var/log", "Media" to "/srv/media", "Backups" to "/srv/backups").filter { state.entry(it.second)?.directory == true }
    LazyColumn(contentPadding=PaddingValues(start=16.dp,end=16.dp,bottom=84.dp), verticalArrangement=Arrangement.spacedBy(9.dp)) {
        item(key = "server-root") { BrowserServerCard(server, "Browse server root  /") { open("/") } }
        if (state.volumes.isNotEmpty()) item(key = "storage-locations") { SectionLabel("Storage locations", modifier = Modifier.animateItem(NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement, NexoraMotion.spec(NexoraMotion.Fast))) }
        items(state.volumes, key = { "volume:${it.id}" }) { volume -> ShadedCard(onClick = { open(volume.path) }, modifier = Modifier.animateItem(NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement, NexoraMotion.spec(NexoraMotion.Fast)).fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                FileIconBadge(Mark.Drive); Column(Modifier.weight(1f)) { Text(volume.name, style = MaterialTheme.typography.titleSmall); Text("${volume.path} · ${volume.detail}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }; Glyph(Mark.Next, Modifier.size(16.dp))
            }
        } }
        item(key = "quick-access") { SectionLabel("Quick access", modifier = Modifier.animateItem(NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement, NexoraMotion.spec(NexoraMotion.Fast))) }
        items(shortcuts.chunked(2), key = { "shortcut:${it.first().second}" }) { pair ->
            Row(Modifier.animateItem(NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement, NexoraMotion.spec(NexoraMotion.Fast)), horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            pair.forEach { (label,path) -> ShadedCard(onClick={open(path)}, modifier=Modifier.weight(1f),shape=RoundedCornerShape(11.dp)) { Row(Modifier.heightIn(min=48.dp).padding(horizontal=12.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) { Glyph(Mark.Folder,Modifier.size(19.dp)); Text(label,style=MaterialTheme.typography.labelLarge) } } }; if(pair.size==1) Spacer(Modifier.weight(1f))
        } }
        item(key = "favorites") { SectionLabel("Favorites", state.favorites.size, Modifier.animateItem(NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement, NexoraMotion.spec(NexoraMotion.Fast))) }
        if (state.favorites.isEmpty()) item(key = "empty-favorites") { EmptyNote("Star a file or folder to pin it here.", Modifier.animateItem(NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement, NexoraMotion.spec(NexoraMotion.Fast))) }
        items(state.favorites.mapNotNull { state.entry(it) },key={"fav:${it.path}"}) { file -> FileTile(file,state,false,false,false,{open(file.path)}, {action(EntryAction.Select,listOf(file.path))},action, showPath=true, modifier = Modifier.animateItem(NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement, NexoraMotion.spec(NexoraMotion.Fast))) }
        item(key = "recents") { SectionLabel("Recently opened", state.recents.size, Modifier.animateItem(NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement, NexoraMotion.spec(NexoraMotion.Fast))) }
        if (state.recents.isEmpty()) item(key = "empty-recents") { EmptyNote("Files and folders you open will appear here.", Modifier.animateItem(NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement, NexoraMotion.spec(NexoraMotion.Fast))) }
        items(state.recents.mapNotNull { state.entry(it) },key={"recent:${it.path}"}) { file -> FileTile(file,state,false,false,false,{open(file.path)}, {action(EntryAction.Select,listOf(file.path))},action, showPath=true, modifier = Modifier.animateItem(NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement, NexoraMotion.spec(NexoraMotion.Fast))) }
    }
}
@Composable
internal fun BrowserServerCard(server: String, detail: String, open: (() -> Unit)?) {
    val contents: @Composable ColumnScope.() -> Unit = {
        Row(
            Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            FileIconBadge(Mark.Drive)
            Column(Modifier.weight(1f)) {
                Text(server, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(detail, style = MaterialTheme.typography.bodySmall)
            }
            if (open != null) Glyph(Mark.Next, Modifier.size(18.dp))
        }
    }
    if (open == null) ShadedCard(Modifier.fillMaxWidth(), content = contents)
    else ShadedCard(onClick = open, modifier = Modifier.fillMaxWidth(), content = contents)
}

@Composable internal fun SectionLabel(text:String,count:Int?=null,modifier:Modifier=Modifier) { Row(modifier.fillMaxWidth().padding(top=8.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) { Text(text,Modifier.semantics { heading() },style=MaterialTheme.typography.titleSmall,fontWeight=FontWeight.SemiBold); if(count!=null) Text(count.toString(),style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant) } }
@Composable internal fun EmptyNote(text:String,modifier:Modifier=Modifier) { Text(text,modifier.fillMaxWidth().padding(12.dp),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant) }
@Composable internal fun Crumbs(
    path: String, go: (String) -> Unit, home: () -> Unit, favorite: Boolean,
    canNavigate: Boolean = true, canFavorite: Boolean = true, star: () -> Unit
) {
    val scroll=rememberScrollState(); LaunchedEffect(path,scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
    Row(Modifier.fillMaxWidth().padding(horizontal=12.dp),verticalAlignment=Alignment.CenterVertically) {
        Row(Modifier.weight(1f).shadedSurface(RoundedCornerShape(12.dp)).horizontalScroll(scroll),verticalAlignment=Alignment.CenterVertically) {
            Tool(Mark.Home,"Files home",home)
            MotionTextButton(onClick={go("/")}, enabled = canNavigate) { Text("/") }
            val parts=path.split('/').filter { it.isNotEmpty() }
            parts.forEachIndexed { index,name -> Glyph(Mark.Next,Modifier.size(12.dp)); MotionTextButton(onClick={go("/"+parts.take(index+1).joinToString("/"))}, enabled = canNavigate) { Text(name) } }
        }
        Tool(Mark.Star,if(favorite) "Remove folder from favorites" else "Favorite this folder",star, filled=favorite, enabled=canFavorite)
    }
}

@Composable internal fun DirectoryList(files:List<VirtualFile>, state:FilesState, grid:Boolean, selected:List<String>, open:(String)->Unit, toggle:(String)->Unit, action:(EntryAction,List<String>)->Unit) {
    LazyVerticalGrid(columns=if(grid) GridCells.Adaptive(145.dp) else GridCells.Fixed(1),contentPadding=PaddingValues(start=12.dp,end=12.dp,bottom=88.dp,top=4.dp), horizontalArrangement=Arrangement.spacedBy(7.dp),verticalArrangement=Arrangement.spacedBy(if(grid) 7.dp else 5.dp)) {
        if (files.isEmpty()) {
            item(key = "empty-directory", span = { GridItemSpan(maxLineSpan) }) {
                EmptyNote("No items to show. Try a different search, show hidden files, or add an item.", Modifier.animateItem(NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement, NexoraMotion.spec(NexoraMotion.Fast)))
            }
        }
        items(files, key = { it.path }) { file ->
            FileTile(
                file, state, grid, file.path in selected, selected.isNotEmpty(),
                { if (selected.isEmpty()) open(file.path) else toggle(file.path) }, { toggle(file.path) },
                action, modifier = Modifier.animateItem(NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement, NexoraMotion.spec(NexoraMotion.Fast))
            )
        }
    }
}
@OptIn(ExperimentalFoundationApi::class)
@Composable private fun FileTile(
    file: VirtualFile, state: FilesState, grid: Boolean, selected: Boolean, selecting: Boolean,
    click: () -> Unit, longClick: () -> Unit, action: (EntryAction, List<String>) -> Unit,
    modifier: Modifier = Modifier, showPath: Boolean = false
) {
    var menu by remember { mutableStateOf(false) }
    val count=if(file.directory) state.children(file.path).size else 0
    val subtitle=when { showPath -> file.path; file.directory -> "Folder · $count ${if(count==1) "item" else "items"}"; else -> "${formatBytes(file.sizeBytes)} · ${file.kind.name}" }
    val haptic = rememberNexoraHaptics()
    BrowserFileTile(
        name = file.name,
        subtitle = subtitle,
        mark = file.kind.mark,
        grid = grid,
        starred = file.path in state.favorites,
        click = click,
        modifier = modifier,
        selected = selected,
        selecting = selecting,
        longClick = {
            if (file.path != "/") haptic(HapticFeedbackType.LongPress)
            longClick()
        }
    ) {
        if (!selecting) Box {
            Tool(Mark.More, "Actions for ${file.name}", { menu = true })
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                EntryAction.entries.filter {
                    file.path != "/" || it in listOf(EntryAction.Favorite, EntryAction.Properties)
                }.forEach { entry ->
                    val label = if (entry == EntryAction.Favorite && file.path in state.favorites) {
                        "Remove from favorites"
                    } else entry.label
                    DropdownMenuItem(text = { Text(label) }, onClick = {
                        menu = false
                        action(entry, listOf(file.path))
                    })
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun BrowserFileTile(
    name: String,
    subtitle: String,
    mark: Mark,
    grid: Boolean,
    starred: Boolean,
    click: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    selected: Boolean = false,
    selecting: Boolean = false,
    longClick: (() -> Unit)? = null,
    thumbnail: androidx.compose.ui.graphics.ImageBitmap? = null,
    overflow: @Composable () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val tile = modifier.fillMaxWidth()
        .motionPress(interactionSource, enabled)
        .shadedSurface(RoundedCornerShape(if (grid) 13.dp else 10.dp), elevated = selected)
        .combinedClickable(
            interactionSource = interactionSource,
            indication = LocalIndication.current,
            enabled = enabled,
            onClick = click,
            onLongClick = longClick,
            onLongClickLabel = longClick?.let { "Select $name" },
            hapticFeedbackEnabled = false
        )
        .semantics { if (selecting) this.selected = selected }

    @Composable fun titleAndDetails() {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                name, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleSmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            if (starred) Glyph(Mark.Star, Modifier.size(12.dp), MaterialTheme.colorScheme.primary, true)
        }
        Text(
            subtitle, style = MaterialTheme.typography.bodySmall, maxLines = 1,
            overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }

    if (grid) {
        Column(tile.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (thumbnail == null || selected) FileIconBadge(mark, selected)
                else androidx.compose.foundation.Image(thumbnail, contentDescription = null, modifier = Modifier.size(48.dp),
                    contentScale = androidx.compose.ui.layout.ContentScale.Crop)
                Spacer(Modifier.weight(1f))
                overflow()
            }
            Spacer(Modifier.height(7.dp))
            titleAndDetails()
        }
    } else {
        Row(
            tile.heightIn(min = 56.dp).padding(start = 10.dp, end = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            FileIconBadge(mark, selected)
            Column(Modifier.weight(1f)) { titleAndDetails() }
            overflow()
        }
    }
}
