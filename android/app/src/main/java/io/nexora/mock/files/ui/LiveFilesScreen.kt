package io.nexora.mock.files.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.nexora.mock.design.MotionDestination
import io.nexora.mock.design.MotionFloatingActionButton
import io.nexora.mock.design.rememberNexoraHaptics
import io.nexora.mock.files.live.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

private const val LOCATION_POLL_MS = 10_000L
private val navigationSaver = listSaver<List<FileTarget>, String>(
    save = { stack -> stack.flatMap { listOf(it.locationId, it.path) } },
    restore = { values -> values.chunked(2).map { FileTarget(it[0], it[1]) } }
)

private data class NameChange(val target: FileTarget, val originalName: String? = null)
private enum class LocationPicker { Browse, CreateFolder }

/** The paired route mounts only inside the verified server's existing navigation scope. */
@Composable
internal fun FilesScreen(
    client: FilesDataSource,
    history: LiveFilesHistory,
    serverName: String,
    modifier: Modifier = Modifier
) {
    val localHistory by history.state.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    val foreground = lifecycleState.isAtLeast(Lifecycle.State.STARTED)
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val haptic = rememberNexoraHaptics()

    var stack by rememberSaveable(stateSaver = navigationSaver) { mutableStateOf(emptyList<FileTarget>()) }
    val target = stack.lastOrNull()
    val directoryStates = rememberSaveableStateHolder()
    var stateKeys by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var direction by remember { mutableIntStateOf(1) }
    var pendingRecent by remember { mutableStateOf<FileTarget?>(null) }
    var order by rememberSaveable { mutableStateOf(FileOrder.Name) }
    var descending by rememberSaveable { mutableStateOf(false) }
    var hidden by rememberSaveable { mutableStateOf(false) }
    var grid by rememberSaveable { mutableStateOf(false) }
    var sortDialog by remember { mutableStateOf(false) }
    var locationPicker by remember { mutableStateOf<LocationPicker?>(null) }
    var pendingCreate by remember { mutableStateOf<FileTarget?>(null) }
    var options by remember(target) { mutableStateOf(false) }
    var info by remember(target) { mutableStateOf<FileTarget?>(null) }
    var change by remember(target) { mutableStateOf<NameChange?>(null) }
    var changing by remember { mutableStateOf(false) }
    var changeError by remember(change) { mutableStateOf<String?>(null) }
    var revision by remember { mutableIntStateOf(0) }

    var catalog by remember(client) { mutableStateOf(client.cachedLocations()) }
    var catalogIssue by remember(client) { mutableStateOf<LiveFilesFailure?>(null) }
    var catalogRevision by remember { mutableIntStateOf(0) }

    fun notice(message: String) {
        scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            snackbar.showSnackbar(message)
        }
    }

    fun disconnected(failure: LiveFilesFailure) {
        if (failure.code == "disconnected") {
            catalogIssue = failure
        }
    }

    fun open(destination: FileTarget) {
        pendingCreate = null
        if (target == destination) return
        direction = if (target != null && target.locationId == destination.locationId &&
            (destination.path.isEmpty() || target.path.startsWith("${destination.path}/"))
        ) -1 else 1
        pendingRecent = destination
        stack = (stack + destination).takeLast(48)
    }

    fun back() {
        direction = -1
        pendingRecent = null
        pendingCreate = null
        if (target != null) stack = stack.dropLast(1)
    }

    fun home() {
        direction = -1
        pendingRecent = null
        pendingCreate = null
        stack = emptyList()
    }

    fun saveHistory(operation: suspend () -> Unit) {
        scope.launch {
            try {
                operation()
            } catch (failure: LiveFilesFailure) {
                notice(fileMessage(failure))
            }
        }
    }

    fun refresh() {
        catalogRevision++
        revision++
    }

    val canGoBack = target != null
    BackHandler(enabled = canGoBack) { back() }

    LaunchedEffect(client, foreground, catalogRevision) {
        if (!foreground) return@LaunchedEffect
        while (true) {
            try {
                val result = client.locations()
                currentCoroutineContext().ensureActive()
                catalog = result
                catalogIssue = null
            } catch (failure: LiveFilesFailure) {
                currentCoroutineContext().ensureActive()
                catalogIssue = failure
                if (failure.code in setOf("host_key", "key_missing", "key_rejected", "sftp_unavailable")) return@LaunchedEffect
            }
            delay(LOCATION_POLL_MS)
        }
    }

    val locations = catalog?.locations.orEmpty()
    val location = locations.firstOrNull { it.id == target?.locationId }
    val canList = foreground && location != null && catalogIssue == null
    var page by remember(client, target, order, descending, hidden) {
        mutableStateOf(target?.let { client.cached(it, order, descending, hidden) })
    }
    var freshPage by remember(client, target, order, descending, hidden, revision, canList) {
        mutableStateOf(false)
    }
    var browseIssue by remember(client, target, order, descending, hidden, revision, canList) {
        mutableStateOf<LiveFilesFailure?>(null)
    }
    var loadMore by remember(client, target, order, descending, hidden, revision, canList) {
        mutableStateOf<String?>(null)
    }
    var pagingIssue by remember(client, target, order, descending, hidden, revision, canList) {
        mutableStateOf<LiveFilesFailure?>(null)
    }

    LaunchedEffect(client, target, order, descending, hidden, revision, canList, loadMore) {
        if (target == null || !canList) return@LaunchedEffect
        val cursor = loadMore
        try {
            val result = client.list(target, order, descending, hidden, cursor)
            currentCoroutineContext().ensureActive()
            page = if (cursor == null) result else result.copy(
                entries = (page?.entries.orEmpty() + result.entries).distinctBy { it.path }
            )
            browseIssue = null
            freshPage = true
            pagingIssue = null
            if (pendingRecent == target && cursor == null) {
                pendingRecent = null
                val bookmark = LiveBookmark(target, location.nameFor(target), true)
                saveHistory { history.record(bookmark) }
            }
        } catch (failure: LiveFilesFailure) {
            currentCoroutineContext().ensureActive()
            disconnected(failure)
            if (cursor == null) {
                browseIssue = failure
                freshPage = false
            } else pagingIssue = failure
        }
    }

    val currentCatalogIssue = catalogIssue
    val currentBrowseIssue = browseIssue
    val currentPage = page
    val currentEntries = currentPage?.entries.orEmpty()
    val writable = canList && freshPage && currentCatalogIssue == null && location?.readOnly == false && currentPage?.writable == true
    val favoriteTargets = localHistory.favorites.mapTo(mutableSetOf()) { it.target }
    val selectedInfo = info
    val writableLocations = locations.filterNot { it.readOnly }
    val directoryKey = target?.let { "${it.locationId}:${it.path}" } ?: "files-home"
    LaunchedEffect(directoryKey) {
        val keys = (stateKeys - directoryKey) + directoryKey
        val retained = keys.takeLast(48)
        (keys - retained.toSet()).forEach(directoryStates::removeState)
        stateKeys = ArrayList(retained)
    }

    LaunchedEffect(pendingCreate, target, currentPage, writable) {
        if (target != null && pendingCreate == target && freshPage && currentPage != null) {
            pendingCreate = null
            if (writable) change = NameChange(target)
            else notice("This folder is read-only.")
        }
    }

    Box(modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().padding(start = if (canGoBack) 4.dp else 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (canGoBack) Tool(Mark.Back, "Back in Files", ::back)
                Text(
                    "Files",
                    Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold
                )
                if (target != null) {
                    Box {
                        Tool(Mark.More, "Folder options", { options = true })
                        DropdownMenu(options, { options = false }) {
                            DropdownMenuItem(text = { Text("Sort & display") }, onClick = {
                                options = false
                                sortDialog = true
                            })
                            DropdownMenuItem(text = { Text(if (hidden) "Hide hidden files" else "Show hidden files") }, onClick = {
                                options = false
                                hidden = !hidden
                            })
                            DropdownMenuItem(text = { Text("Refresh folder") }, onClick = {
                                options = false
                                refresh()
                            })
                            DropdownMenuItem(text = { Text("Folder properties") }, enabled = currentPage != null, onClick = {
                                options = false
                                info = target
                            })
                        }
                    }
                }
            }

            MotionDestination(target, direction, modifier = Modifier.weight(1f).fillMaxWidth()) {
                directoryStates.SaveableStateProvider(directoryKey) {
                    if (target == null) {
                        LiveFilesHome(
                            server = serverName,
                            catalog = catalog,
                            issue = catalogIssue,
                            favorites = localHistory.favorites,
                            recents = localHistory.recent,
                            onRetry = ::refresh,
                            open = ::open,
                            showInfo = { info = it },
                            toggleFavorite = { bookmark -> saveHistory { history.toggle(bookmark) } },
                            clearRecent = { saveHistory { history.clearRecent() } }
                        )
                    } else {
                        Column(Modifier.fillMaxSize()) {
                            LiveLocationSelector(location, enabled = locations.isNotEmpty(), onClick = { locationPicker = LocationPicker.Browse })
                            Crumbs(
                                path = location?.absolutePath(target) ?: "/" + target.path,
                                go = { path ->
                                    val base = location?.mountPath?.trimEnd('/') ?: return@Crumbs
                                    if (canList && (base.isEmpty() || path == base || path.startsWith("$base/"))) {
                                        open(target.copy(path = path.removePrefix(base).trimStart('/')))
                                    } else if (canList) {
                                        locations.firstOrNull { it.mountPath == "/" && !it.isHome }?.let { root ->
                                            open(FileTarget(root.id, path.trimStart('/')))
                                        }
                                    }
                                },
                                home = ::home,
                                favorite = target in favoriteTargets,
                                star = {
                                    val bookmark = LiveBookmark(target, location?.nameFor(target).orEmpty(), true)
                                    saveHistory { history.toggle(bookmark) }
                                },
                                canNavigate = canList,
                                canFavorite = currentPage != null
                            )

                            when {
                                currentPage != null && (!foreground || location == null || currentCatalogIssue != null || currentBrowseIssue != null) -> {
                                    val issue = currentBrowseIssue ?: currentCatalogIssue
                                    val status = issue?.let(::fileMessage) ?: if (location == null) "Storage location unavailable" else null
                                    LiveFilesStatus(listOfNotNull("Cached folder", status).joinToString(" · "), ::refresh)
                                }
                                currentPage != null && !freshPage -> LinearProgressIndicator(Modifier.fillMaxWidth())
                            }
                            when {
                                currentPage != null -> {
                                    LiveFolderToolbar(
                                        count = currentEntries.size,
                                        hasMore = currentPage.nextCursor != null,
                                        order = order,
                                        descending = descending,
                                        grid = grid,
                                        parent = if (target.path.isEmpty()) null else {
                                            { open(target.copy(path = target.path.substringBeforeLast('/', ""))) }
                                        },
                                        onSort = { sortDialog = true },
                                        onGrid = { grid = !grid }
                                    )
                                    if (!writable) EmptyNote("Read-only folder")
                                    key(target) {
                                        LiveDirectory(
                                            entries = currentEntries,
                                            locationId = target.locationId,
                                            grid = grid,
                                            favorites = favoriteTargets,
                                            writable = writable && !changing,
                                            canRename = writable && currentPage.canRename && !changing,
                                            hasMore = currentPage.nextCursor != null,
                                            loadingMore = loadMore == currentPage.nextCursor && loadMore != null && pagingIssue == null,
                                            pagingMessage = pagingIssue?.let(::fileMessage),
                                            onMore = {
                                                if (pagingIssue != null) refresh()
                                                else loadMore = currentPage.nextCursor
                                            },
                                            open = ::open,
                                            showInfo = { info = it },
                                            toggleFavorite = { bookmark -> saveHistory { history.toggle(bookmark) } },
                                            rename = { fileTarget, name -> change = NameChange(fileTarget, name) }
                                        )
                                    }
                                }
                                currentCatalogIssue != null -> LiveFilesStatus(fileMessage(currentCatalogIssue), ::refresh)
                                catalog == null -> LiveFilesStatus("Finding server storage…")
                                location == null -> LiveFilesStatus("This storage location is unavailable.", ::refresh)
                                currentBrowseIssue != null -> LiveFilesStatus(fileMessage(currentBrowseIssue), ::refresh)
                                else -> LiveFilesStatus("Loading folder…")
                            }
                        }
                    }
                }
            }
        }

        if (writable || (target == null && currentCatalogIssue == null && writableLocations.isNotEmpty())) {
            MotionFloatingActionButton(
                onClick = {
                    if (target == null) locationPicker = LocationPicker.CreateFolder
                    else if (!changing) change = NameChange(target)
                },
                shape = RoundedCornerShape(17.dp),
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp).semantics {
                    contentDescription = "Create folder"
                }
            ) { Glyph(Mark.Plus) }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
    }

    locationPicker?.let { picker ->
        val creating = picker == LocationPicker.CreateFolder
        LiveLocationPicker(
            locations = if (creating) writableLocations else locations,
            active = target?.locationId,
            title = if (creating) "Create folder in" else "Storage locations",
            dismiss = { locationPicker = null }
        ) { location ->
            locationPicker = null
            val destination = FileTarget(location.id)
            open(destination)
            if (creating) pendingCreate = destination
        }
    }

    if (sortDialog) {
        LiveSortDialog(order, descending, { order = it }, { descending = it }, { sortDialog = false })
    }

    if (selectedInfo != null) {
        LiveInfoDialog(
            client = client,
            target = selectedInfo,
            location = locations.firstOrNull { it.id == selectedInfo.locationId },
            ready = foreground && catalog != null,
            dismiss = { info = null },
            onFailure = ::disconnected,
            onLoaded = { entry ->
                val name = locations.firstOrNull { it.id == selectedInfo.locationId }?.nameFor(selectedInfo) ?: entry.name
                saveHistory { history.record(LiveBookmark(selectedInfo, name, entry.directory)) }
            }
        )
    }

    change?.let { request ->
        val submitAllowed = writable && target?.locationId == request.target.locationId &&
            (request.originalName == null || currentPage?.canRename == true)
        LiveNameDialog(
            originalName = request.originalName,
            busy = changing,
            writable = submitAllowed,
            error = changeError,
            onEdit = { changeError = null },
            dismiss = { change = null }
        ) { name ->
            if (!changing && submitAllowed) {
                changing = true
                scope.launch {
                    try {
                        if (request.originalName == null) client.mkdir(request.target, name)
                        else {
                            val renamed = client.rename(request.target, name)
                            currentCoroutineContext().ensureActive()
                            val old = request.target
                            stack = stack.map { visit ->
                                if (visit.locationId == old.locationId &&
                                    (visit.path == old.path || visit.path.startsWith("${old.path}/"))
                                ) visit.copy(path = renamed.path + visit.path.removePrefix(old.path))
                                else visit
                            }
                            saveHistory { history.rename(old, renamed.name) }
                        }
                        currentCoroutineContext().ensureActive()
                        change = null
                        refresh()
                        haptic(HapticFeedbackType.Confirm)
                        notice(if (request.originalName == null) "Folder created" else "Renamed")
                    } catch (failure: LiveFilesFailure) {
                        currentCoroutineContext().ensureActive()
                        disconnected(failure)
                        changeError = fileMessage(failure)
                    } finally {
                        changing = false
                    }
                }
            }
        }
    }
}

internal fun LiveLocation.nameFor(target: FileTarget): String =
    target.path.substringAfterLast('/').ifEmpty { name }

internal fun LiveLocation.absolutePath(target: FileTarget): String =
    if (target.path.isEmpty()) mountPath else "${mountPath.trimEnd('/')}/${target.path}"

internal fun fileMessage(failure: LiveFilesFailure): String =
    if (failure.code == "disconnected") "Server connection lost. Reconnecting…"
    else failure.message ?: "The server could not complete the Files request."
