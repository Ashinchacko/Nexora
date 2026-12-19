package io.nexora.mock.files.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.NexoraMotion
import io.nexora.mock.design.ShadedCard
import io.nexora.mock.design.formatBytes
import io.nexora.mock.files.live.*

@Composable
internal fun LiveFilesHome(
    server: String,
    catalog: LiveCatalog?,
    issue: LiveFilesFailure?,
    favorites: List<LiveBookmark>,
    recents: List<LiveBookmark>,
    onRetry: () -> Unit,
    onChooseLocation: () -> Unit,
    open: (FileTarget) -> Unit,
    showInfo: (FileTarget) -> Unit,
    toggleFavorite: (LiveBookmark) -> Unit,
    clearRecent: () -> Unit
) {
    val locations = catalog?.locations.orEmpty()
    val system = locations.firstOrNull { it.system && it.mountPath == "/" }
    val byId = locations.associateBy { it.id }
    val favoriteTargets = favorites.mapTo(mutableSetOf()) { it.target }

    LazyColumn(
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 84.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp)
    ) {
        item(key = "server-root") {
            val serverAction: (() -> Unit)? = when {
                system != null -> { { open(FileTarget(system.id)) } }
                locations.isNotEmpty() -> onChooseLocation
                else -> null
            }
            BrowserServerCard(
                server = server,
                detail = when {
                    system != null -> "Browse server root  /"
                    locations.isNotEmpty() -> "Choose a storage location"
                    issue != null -> "Files unavailable"
                    else -> "Checking storage locations"
                },
                open = serverAction
            )
        }
        item(key = "storage-locations") { SectionLabel("Storage locations") }
        if (issue != null) {
            item(key = "storage-error") { LiveFilesStatus(fileMessage(issue), onRetry) }
        } else if (catalog == null) {
            item(key = "storage-loading") { LiveFilesStatus("Finding server storage…") }
        } else {
            if (locations.isEmpty()) item(key = "storage-empty") {
                LiveFilesStatus("No storage locations are available.", onRetry)
            }
            items(locations, key = { "volume:${it.id}" }) { location ->
                LocationCard(location, Modifier.animateItem(
                    NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement, NexoraMotion.spec(NexoraMotion.Fast)
                )) { open(FileTarget(location.id)) }
            }
            val shortcuts = catalog.quickAccess.filter { it.target.locationId in byId }
            if (shortcuts.isNotEmpty()) item(key = "quick-access") { SectionLabel("Quick access") }
            items(shortcuts.chunked(2)) { pair ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    pair.forEach { shortcut ->
                        ShadedCard(
                            onClick = { open(shortcut.target) }, modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(11.dp)
                        ) {
                            Row(
                                Modifier.heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Glyph(Mark.Folder, Modifier.size(19.dp))
                                Text(shortcut.label, style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                    if (pair.size == 1) Spacer(Modifier.weight(1f))
                }
            }
            item(key = "favorites") { SectionLabel("Favorites", favorites.size) }
            if (favorites.isEmpty()) item(key = "favorites-empty") {
                EmptyNote("Star a file or folder to pin it here.")
            }
            items(favorites, key = { "favorite:${it.target.locationId}:${it.target.path}" }) { bookmark ->
                BookmarkTile(bookmark, byId[bookmark.target.locationId], true, open, showInfo, toggleFavorite)
            }
            item(key = "recents") {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { SectionLabel("Recently opened", recents.size) }
                    if (recents.isNotEmpty()) MotionTextButton(onClick = clearRecent) { Text("Clear") }
                }
            }
            if (recents.isEmpty()) item(key = "recents-empty") {
                EmptyNote("Files and folders you open will appear here.")
            }
            items(recents, key = { "recent:${it.target.locationId}:${it.target.path}" }) { bookmark ->
                BookmarkTile(bookmark, byId[bookmark.target.locationId], bookmark.target in favoriteTargets,
                    open, showInfo, toggleFavorite)
            }
        }
    }
}

@Composable
internal fun LiveFilesStatus(message: String, retry: (() -> Unit)? = null) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
        EmptyNote(message)
        if (retry != null) MotionTextButton(onClick = retry) { Text("Retry") }
    }
}

@Composable
private fun LocationCard(
    location: LiveLocation,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    onClick: () -> Unit
) {
    ShadedCard(
        onClick = onClick,
        modifier = modifier.fillMaxWidth().semantics { this.selected = selected }
    ) {
        Row(
            Modifier.heightIn(min = 56.dp).padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            FileIconBadge(Mark.Drive, selected)
            Column(Modifier.weight(1f)) {
                Text(location.name, style = MaterialTheme.typography.titleSmall)
                Text(
                    listOfNotNull(
                        location.mountPath, location.fsType.takeIf { it.isNotEmpty() }, location.raid
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                val used = location.usedBytes?.let(::formatBytes) ?: "—"
                val total = location.totalBytes?.let(::formatBytes) ?: "—"
                Text(
                    "$used used / $total total" + if (location.readOnly) " · Read only" else "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Glyph(Mark.Next, Modifier.size(16.dp))
        }
    }
}

@Composable
internal fun LiveLocationSelector(location: LiveLocation?, enabled: Boolean, onClick: () -> Unit) {
    if (location != null) {
        LocationCard(location, Modifier.padding(start = 12.dp, end = 12.dp, bottom = 6.dp), onClick = onClick)
    } else if (enabled) {
        MotionTextButton(onClick, Modifier.padding(horizontal = 12.dp)) { Text("Choose storage location") }
    }
}

@Composable
internal fun LiveLocationPicker(
    locations: List<LiveLocation>,
    active: String?,
    title: String,
    dismiss: () -> Unit,
    choose: (LiveLocation) -> Unit
) {
    NexoraDialog(
        onDismissRequest = dismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (locations.isEmpty()) EmptyNote("No storage locations are available.")
                locations.forEach { location ->
                    LocationCard(location, selected = location.id == active) { choose(location) }
                }
            }
        },
        confirmButton = { MotionTextButton(onClick = dismiss) { Text("Close") } }
    )
}

@Composable
internal fun LiveFolderToolbar(
    count: Int,
    hasMore: Boolean,
    order: FileOrder,
    descending: Boolean,
    grid: Boolean,
    parent: (() -> Unit)?,
    onSort: () -> Unit,
    onGrid: () -> Unit
) {
    Row(
        Modifier.fillMaxWidth().padding(start = 14.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            if (hasMore) "$count loaded" else "$count ${if (count == 1) "item" else "items"}",
            Modifier.weight(1f), style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        MotionTextButton(onClick = onSort) { Text("${order.label} ${if (descending) "↓" else "↑"}") }
        if (parent != null) Tool(Mark.Up, "Parent folder", parent)
        Tool(if (grid) Mark.ListView else Mark.Grid, if (grid) "Switch to list" else "Switch to grid", onGrid)
    }
}

private val FileOrder.label: String get() = when (this) {
    FileOrder.Name -> "Name"
    FileOrder.Size -> "Size"
    FileOrder.Modified -> "Modified"
}

@Composable
internal fun LiveSortDialog(
    order: FileOrder,
    descending: Boolean,
    select: (FileOrder) -> Unit,
    setDescending: (Boolean) -> Unit,
    dismiss: () -> Unit
) {
    NexoraDialog(
        onDismissRequest = dismiss,
        title = { Text("Sort & display") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                FileOrder.entries.forEach {
                    MotionTextButton(
                        onClick = { select(it) },
                        modifier = Modifier.fillMaxWidth().semantics { selected = it == order }
                    ) { Text(it.label) }
                }
                HorizontalDivider()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(descending, setDescending)
                    Text("Descending")
                }
                EmptyNote("Folders appear first.")
            }
        },
        confirmButton = { MotionTextButton(onClick = dismiss) { Text("Done") } }
    )
}

@Composable
internal fun LiveDirectory(
    entries: List<LiveEntry>,
    locationId: String,
    grid: Boolean,
    favorites: Set<FileTarget>,
    writable: Boolean,
    hasMore: Boolean,
    loadingMore: Boolean,
    pagingMessage: String?,
    onMore: () -> Unit,
    open: (FileTarget) -> Unit,
    showInfo: (FileTarget) -> Unit,
    toggleFavorite: (LiveBookmark) -> Unit,
    rename: (FileTarget, String) -> Unit
) {
    LazyVerticalGrid(
        columns = if (grid) GridCells.Adaptive(145.dp) else GridCells.Fixed(1),
        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 88.dp, top = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        verticalArrangement = Arrangement.spacedBy(if (grid) 7.dp else 5.dp)
    ) {
        if (entries.isEmpty()) item(key = "empty-directory", span = { GridItemSpan(maxLineSpan) }) {
            EmptyNote("No items to show.")
        }
        items(entries, key = { "entry:${it.path}" }) { entry ->
            val target = FileTarget(locationId, entry.path)
            val bookmark = LiveBookmark(target, entry.name, entry.directory)
            LiveFileTile(
                bookmark = bookmark,
                subtitle = if (entry.directory) "Folder" else formatBytes(entry.sizeBytes),
                grid = grid,
                favorite = target in favorites,
                available = true,
                open = open,
                info = showInfo,
                toggleFavorite = toggleFavorite,
                rename = { rename(target, entry.name) },
                writable = writable,
                modifier = Modifier.animateItem(
                    NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement, NexoraMotion.spec(NexoraMotion.Fast)
                )
            )
        }
        if (hasMore || pagingMessage != null) item(key = "more", span = { GridItemSpan(maxLineSpan) }) {
            Column {
                if (pagingMessage != null) EmptyNote(pagingMessage)
                MotionTextButton(onClick = onMore, enabled = !loadingMore) {
                    Text(when {
                        loadingMore -> "Loading more…"
                        pagingMessage != null -> "Refresh folder"
                        else -> "Load more"
                    })
                }
            }
        }
    }
}

@Composable
private fun BookmarkTile(
    bookmark: LiveBookmark,
    location: LiveLocation?,
    favorite: Boolean,
    open: (FileTarget) -> Unit,
    info: (FileTarget) -> Unit,
    toggle: (LiveBookmark) -> Unit
) {
    val subtitle = when {
        location == null -> "Storage location unavailable"
        bookmark.target.path.isEmpty() -> location.mountPath
        else -> "${location.mountPath.trimEnd('/')}/${bookmark.target.path}"
    }
    LiveFileTile(bookmark, subtitle, grid = false, favorite = favorite, available = location != null,
        open = open, info = info, toggleFavorite = toggle)
}

@Composable
private fun LiveFileTile(
    bookmark: LiveBookmark,
    subtitle: String,
    grid: Boolean,
    favorite: Boolean,
    available: Boolean,
    open: (FileTarget) -> Unit,
    info: (FileTarget) -> Unit,
    toggleFavorite: (LiveBookmark) -> Unit,
    modifier: Modifier = Modifier,
    rename: (() -> Unit)? = null,
    writable: Boolean = false
) {
    var menu by remember { mutableStateOf(false) }
    BrowserFileTile(
        name = bookmark.name,
        subtitle = subtitle,
        mark = if (bookmark.directory) Mark.Folder else Mark.File,
        grid = grid,
        starred = favorite,
        modifier = modifier,
        enabled = available,
        click = { if (bookmark.directory) open(bookmark.target) else info(bookmark.target) }
    ) {
        Box {
            Tool(Mark.More, "Actions for ${bookmark.name}", { menu = true })
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem(
                    text = { Text(if (favorite) "Remove from favorites" else "Add to favorites") },
                    enabled = available || favorite,
                    onClick = { menu = false; toggleFavorite(bookmark) }
                )
                DropdownMenuItem(text = { Text("Properties & permissions") }, enabled = available, onClick = {
                    menu = false
                    info(bookmark.target)
                })
                if (rename != null) {
                    DropdownMenuItem(text = { Text("Rename") }, enabled = writable, onClick = {
                        menu = false
                        rename()
                    })
                }
            }
        }
    }
}
