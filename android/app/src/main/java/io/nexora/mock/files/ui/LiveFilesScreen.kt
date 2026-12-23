package io.nexora.mock.files.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.nexora.mock.backup.BackupAdministratorDialog
import io.nexora.mock.design.NexoraRefreshBox
import io.nexora.mock.design.MotionDestination
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraBottomSheet
import io.nexora.mock.design.NexoraDialog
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

private data class NameChange(
    val target: FileTarget, val originalName: String? = null, val file: Boolean = false,
    val administrator: Boolean = false, val reviewedEntry: LiveEntry? = null,
)
private data class PasteRequest(val sources: List<FileTarget>, val destination: FileTarget, val move: Boolean)
private data class FileInspection(val target: FileTarget, val permissions: Boolean = false)


/** The paired route mounts only inside the verified server's existing navigation scope. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FilesScreen(
    client: FilesDataSource,
    history: LiveFilesHistory,
    serverName: String,
    modifier: Modifier = Modifier,
    beginDocumentPicker: () -> Boolean = { false },
    endDocumentPicker: () -> Boolean = { false },
) {
    val localHistory by history.state.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    val foreground = lifecycleState.isAtLeast(Lifecycle.State.STARTED)
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val haptic = rememberNexoraHaptics()
    val context = LocalContext.current
    val thumbnails = remember(client) { LiveThumbnails() }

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
    var locationPicker by remember { mutableStateOf(false) }
    var addMenu by remember(target) { mutableStateOf(false) }
    var showTransfers by rememberSaveable { mutableStateOf(false) }
    var foldersFirst by rememberSaveable { mutableStateOf(true) }
    var searchActive by rememberSaveable(target?.locationId, target?.path) { mutableStateOf(false) }
    var clipboard by rememberSaveable(stateSaver = navigationSaver) { mutableStateOf(emptyList<FileTarget>()) }
    var cut by rememberSaveable { mutableStateOf(false) }
    var clipboardEntries by remember(client) { mutableStateOf(emptyMap<FileTarget, LiveEntry>()) }
    var adminClipboard by remember(client) { mutableStateOf<LiveDownload?>(null) }
    var adminClipboardMove by remember(client) { mutableStateOf(false) }
    var adminEntry by remember(client, target) { mutableStateOf<LiveDownload?>(null) }
    var adminReview by remember(client) { mutableStateOf<AdminFileRequest?>(null) }
    var adminPassword by remember(client) { mutableStateOf<AdminFilesPassword?>(null) }
    var conflict by remember { mutableStateOf<PasteRequest?>(null) }
    var extractConflict by remember(client, target) { mutableStateOf<LiveDownload?>(null) }
    var delete by remember { mutableStateOf<List<LiveDownload>>(emptyList()) }
    var batchMode by remember { mutableStateOf<List<FileTarget>>(emptyList()) }
    var edit by remember(target) { mutableStateOf<LiveDownload?>(null) }
    var options by remember(target) { mutableStateOf(false) }
    var info by remember(target) { mutableStateOf<FileInspection?>(null) }
    var change by remember(target) { mutableStateOf<NameChange?>(null) }
    var changing by remember { mutableStateOf(false) }
    var changeError by remember(change) { mutableStateOf<String?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var query by rememberSaveable(target?.locationId, target?.path) { mutableStateOf("") }
    var selection by remember(target) { mutableStateOf(emptySet<FileTarget>()) }
    var pathDialog by remember { mutableStateOf(false) }
    var pathIssue by remember { mutableStateOf<String?>(null) }
    var preview by remember(target) { mutableStateOf<LiveDownload?>(null) }
    var scanQuery by remember(target) { mutableStateOf<String?>(null) }
    var scan by remember(target, scanQuery) { mutableStateOf<LiveScan?>(null) }
    var scanIssue by remember(target, scanQuery) { mutableStateOf<String?>(null) }

    var catalog by remember(client) { mutableStateOf(client.cachedLocations()) }
    var catalogIssue by remember(client) { mutableStateOf<LiveFilesFailure?>(null) }
    var catalogRevision by remember { mutableIntStateOf(0) }
    val locations = catalog?.locations.orEmpty()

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
        val candidate = locations.firstOrNull { it.id == destination.locationId }?.let { location ->
            try {
                SftpPathPolicy.targetFor(location.absolutePath(destination), locations)
            } catch (_: LiveFilesFailure) {
                destination
            }
        } ?: destination
        if (target == candidate) return
        direction = if (target != null && target.locationId == candidate.locationId &&
            (candidate.path.isEmpty() || target.path.startsWith("${candidate.path}/"))
        ) -1 else 1
        pendingRecent = candidate
        stack = (stack + candidate).takeLast(48)
    }

    fun back() {
        direction = -1
        pendingRecent = null
        if (target != null) stack = stack.dropLast(1)
    }

    fun home() {
        direction = -1
        pendingRecent = null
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

    fun navigateBack() {
        when {
            selection.isNotEmpty() -> selection = emptySet()
            searchActive -> { searchActive = false; scanQuery = null; query = "" }
            else -> back()
        }
    }

    val canGoBack = target != null
    BackHandler(enabled = canGoBack, onBack = ::navigateBack)

    var catalogLoading by remember(client) { mutableStateOf(false) }
    var catalogRefreshing by remember(client, target) { mutableStateOf(false) }
    LaunchedEffect(client, foreground, catalogRevision) {
        if (!foreground) return@LaunchedEffect
        while (true) {
            catalogLoading = true
            try {
                val result = client.locations()
                currentCoroutineContext().ensureActive()
                catalog = result
                catalogIssue = null
            } catch (failure: LiveFilesFailure) {
                currentCoroutineContext().ensureActive()
                catalogIssue = failure
                if (failure.code in setOf("host_key", "key_missing", "key_rejected", "sftp_unavailable")) return@LaunchedEffect
            } finally {
                catalogLoading = false
                catalogRefreshing = false
            }
            delay(LOCATION_POLL_MS)
        }
    }

    LaunchedEffect(client, foreground, catalogIssue, showTransfers) {
        if (!foreground || catalogIssue != null || showTransfers) return@LaunchedEffect
        while (true) {
            try {
                if (client.refreshPendingJobs()) revision++
            } catch (failure: LiveFilesFailure) {
                disconnected(failure)
                if (failure.code in setOf("host_key", "key_missing", "key_rejected", "sftp_unavailable")) return@LaunchedEffect
            }
            delay(LOCATION_POLL_MS)
        }
    }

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

    var folderLoading by remember(client, target) { mutableStateOf(false) }
    var folderRefreshing by remember(client, target, order, descending, hidden) { mutableStateOf(false) }
    val pullEnabled = foreground && !catalogLoading && !folderLoading && !catalogRefreshing && !folderRefreshing
    fun pullRefresh() {
        if (!foreground || catalogLoading || folderLoading || catalogRefreshing || folderRefreshing) return
        if (target == null || !canList) {
            catalogRefreshing = true
            catalogRevision++
        } else {
            folderRefreshing = true
            revision++
        }
    }

    LaunchedEffect(client, target, order, descending, hidden, revision, canList, loadMore) {
        if (target == null || !canList) {
            folderRefreshing = false
            return@LaunchedEffect
        }
        val cursor = loadMore
        folderLoading = true
        try {
            var result = client.list(target, order, descending, hidden, cursor)
            // Refresh the loaded page range so a scroll position in the next page
            // does not collapse to the end of the first page.
            if (folderRefreshing && cursor == null) {
                val previousSize = page?.entries?.size ?: 0
                val visited = mutableSetOf<String>()
                while (result.entries.size < previousSize && visited.size < 15) {
                    val next = result.nextCursor?.takeIf(visited::add) ?: break
                    val more = client.list(target, order, descending, hidden, next)
                    result = more.copy(entries = (result.entries + more.entries).distinctBy { it.path })
                }
            }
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
        } finally {
            folderLoading = false
            folderRefreshing = false
        }
    }

    val currentCatalogIssue = catalogIssue
    val currentBrowseIssue = browseIssue
    val currentPage = page
    val contentAllowed = client.supportsContent && canList && freshPage
    var adminAvailable by remember(client, canList) { mutableStateOf(false) }
    val supportsManagement = client.supportsManagement
    LaunchedEffect(client, canList, supportsManagement, catalogRevision) {
        if (!canList || !supportsManagement) return@LaunchedEffect
        adminAvailable = client.adminAvailable()
    }
    LaunchedEffect(foreground) {
        if (!foreground) {
            adminReview = null
            adminEntry = null
            adminClipboard = null
            adminPassword?.answer(null)
        }
    }
    LaunchedEffect(canList) {
        if (!canList) adminReview = null
    }
    LaunchedEffect(client, target, scanQuery, hidden, contentAllowed) {
        val term = scanQuery ?: return@LaunchedEffect
        if (target == null || !contentAllowed) return@LaunchedEffect
        try {
            scan = client.scan(target, term, hidden)
        } catch (failure: LiveFilesFailure) {
            scanIssue = fileMessage(failure)
            disconnected(failure)
        }
    }
    val currentEntries = remember(currentPage, query, scanQuery, scan, order, descending, foldersFirst) {
        val entries = if (scanQuery == null) currentPage?.entries.orEmpty().filter { it.name.contains(query.trim(), ignoreCase = true) }
            else scan?.matches.orEmpty()
        if (foldersFirst) sortLiveEntries(entries, order, descending) else sortedFiles(entries, order, descending)
    }
    val download = rememberLiveDownload(client, contentAllowed, ::notice, beginDocumentPicker, endDocumentPicker)
    val selectedDownloads = (if (scanQuery == null) currentPage?.entries.orEmpty() else scan?.matches.orEmpty()).filter {
        FileTarget(target?.locationId.orEmpty(), it.path) in selection
    }.map { LiveDownload(FileTarget(target?.locationId.orEmpty(), it.path), it) }
    val writable = canList && freshPage && currentPage?.writable == true
    val management = client.supportsManagement && canList && freshPage
    val mutableRows = management && currentPage?.canRename == true && scanQuery == null && !changing
    val adminFolder = adminAvailable && management && currentPage?.filesystemReadOnly == false &&
        target != null && location != null && adminFolderPath(location.absolutePath(target))
    val adminCreate = adminAvailable && management && currentPage?.filesystemReadOnly == false &&
        target != null && location != null && adminCreationParent(location.absolutePath(target))
    val upload = rememberLiveUpload(client, beginDocumentPicker, endDocumentPicker, ::notice, ::refresh)
    val uploadFolder = rememberLiveFolderUpload(client, beginDocumentPicker, endDocumentPicker, ::notice, ::refresh)
    val favoriteTargets = localHistory.favorites.mapTo(mutableSetOf()) { it.target }
    val selectedInfo = info
    val directoryKey = target?.let { "${it.locationId}:${it.path}" } ?: "files-home"
    fun copyText(value: String) {
        val systemClipboard = context.getSystemService(android.content.ClipboardManager::class.java) ?: return
        systemClipboard.setPrimaryClip(android.content.ClipData.newPlainText("Nexora Files", value))
        notice("Copied to clipboard.")
    }

    fun copyPath(file: FileTarget) {
        val path = locations.firstOrNull { it.id == file.locationId }?.absolutePath(file) ?: return
        copyText(path)
    }

    fun queueClipboard(sources: List<FileTarget>, move: Boolean) {
        adminClipboard = null
        clipboard = sources.distinct().take(50)
        clipboardEntries = (if (scanQuery == null) currentPage?.entries.orEmpty() else scan?.matches.orEmpty())
            .associateBy { FileTarget(target?.locationId.orEmpty(), it.path) }.filterKeys { it in clipboard }
        cut = move
        selection = emptySet()
        notice("${clipboard.size} selected for ${if (move) "move" else "copy"}.")
    }

    fun canAdminister(file: FileTarget, entry: LiveEntry): Boolean =
        adminFolder && scanQuery == null && !changing && entry.kind in setOf(RemoteEntryKind.Directory, RemoteEntryKind.File) &&
            locations.firstOrNull { it.id == file.locationId }?.absolutePath(file)?.let { path ->
                adminItemPath(path) && locations.none { it.mountPath == path }
            } == true

    fun prepareAdmin(change: AdminFileChange) {
        if (changing || !management || !adminAvailable || adminReview != null) return
        changing = true
        scope.launch {
            try {
                val prepared = client.prepareAdmin(change)
                currentCoroutineContext().ensureActive()
                changeError = null
                adminReview = prepared
            } catch (failure: LiveFilesFailure) {
                disconnected(failure)
                notice(fileMessage(failure))
            } finally {
                changing = false
            }
        }
    }

    fun paste(request: PasteRequest, policy: FileConflict = FileConflict.Ask, fromClipboard: Boolean = true) {
        if (changing) return
        changing = true
        scope.launch {
            var completed = 0
            var queued = 0
            var skipped = 0
            var unconfirmed = 0
            val failed = mutableListOf<String>()
            try {
                for ((index, source) in request.sources.withIndex()) {
                    try {
                        val result = client.paste(source, request.destination, request.move,
                            if (index == 0) policy else FileConflict.Ask)
                        when {
                            result.skipped -> skipped++
                            result.jobId != null -> queued++
                            else -> completed++
                        }
                        if (fromClipboard && request.move && !result.skipped) clipboard = clipboard - source
                    } catch (failure: LiveFilesFailure) {
                        disconnected(failure)
                        if (failure.code == "conflict") {
                            conflict = request.copy(sources = request.sources.drop(index))
                            break
                        }
                        if (failure.code == "unconfirmed") {
                            unconfirmed++
                            break
                        }
                        failed += fileMessage(failure)
                        if (failure.code == "disconnected") break
                    }
                }
                if ((queued > 0 || unconfirmed > 0) && conflict == null) showTransfers = true
                if (completed > 0 || queued > 0) refresh()
                val counts = listOfNotNull(
                    completed.takeIf { it > 0 }?.let { "$it completed" },
                    queued.takeIf { it > 0 }?.let { "$it queued" },
                    skipped.takeIf { it > 0 }?.let { "$it skipped" },
                    unconfirmed.takeIf { it > 0 }?.let { "$it unconfirmed · check Transfers" },
                    failed.size.takeIf { it > 0 }?.let { "$it failed · ${failed.first()}" },
                )
                if (counts.isNotEmpty()) notice(counts.joinToString(" · "))
            } finally {
                changing = false
            }
        }
    }

    fun pasteHere(destination: FileTarget) {
        val adminItem = adminClipboard ?: if (writable) null else clipboard.singleOrNull()?.let { source ->
            clipboardEntries[source]?.let { LiveDownload(source, it) }
        }
        if (adminItem != null && adminFolder) {
            val move = if (adminClipboard == null) cut else adminClipboardMove
            prepareAdmin(AdminFileChange(
                if (move) AdminFileOperation.Move else AdminFileOperation.Copy, adminItem.target, adminItem.entry,
                destinationFolder = destination,
            ))
        } else if (writable && adminClipboard == null) paste(PasteRequest(clipboard, destination, cut))
    }

    fun extractZip(item: LiveDownload, policy: FileConflict = FileConflict.Ask) {
        if (!management || !writable || changing) return
        changing = true
        scope.launch {
            try {
                val result = client.enqueueExtract(item.target, item.entry, policy)
                if (result.jobId != null) showTransfers = true
                if (result.skipped) notice("ZIP extraction skipped.")
            } catch (failure: LiveFilesFailure) {
                if (failure.code == "conflict" && policy == FileConflict.Ask) {
                    extractConflict = item
                } else {
                    if (failure.code == "unconfirmed") showTransfers = true
                    notice(fileMessage(failure))
                    disconnected(failure)
                }
            } finally {
                changing = false
            }
        }
    }

    fun canDelete(item: LiveDownload): Boolean =
        canOfferFileDeletion(item.entry.kind, mutableRows, canAdminister(item.target, item.entry))

    fun requestDelete(items: List<LiveDownload>) {
        if (items.isEmpty() || changing || !items.all(::canDelete)) return
        val single = items.singleOrNull()
        if (!mutableRows && single != null) {
            prepareAdmin(AdminFileChange(AdminFileOperation.Delete, single.target, single.entry))
        } else if (mutableRows) {
            delete = items
        }
    }

    fun fileAction(action: LiveFileAction, file: FileTarget, entry: LiveEntry) {
        when (action) {
            LiveFileAction.Copy -> queueClipboard(listOf(file), false)
            LiveFileAction.Cut -> queueClipboard(listOf(file), true)
            LiveFileAction.Duplicate -> target?.let { paste(PasteRequest(listOf(file), it, false), FileConflict.KeepBoth, false) }
            LiveFileAction.Edit -> edit = LiveDownload(file, entry)
            LiveFileAction.Extract -> extractZip(LiveDownload(file, entry))
            LiveFileAction.Delete -> requestDelete(listOf(LiveDownload(file, entry)))
            LiveFileAction.Administrator -> adminEntry = LiveDownload(file, entry)
        }
    }
    LaunchedEffect(directoryKey) {
        val keys = (stateKeys - directoryKey) + directoryKey
        val retained = keys.takeLast(48)
        (keys - retained.toSet()).forEach(directoryStates::removeState)
        stateKeys = ArrayList(retained)
    }

    Box(modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().padding(start = if (canGoBack) 4.dp else 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (canGoBack) Tool(Mark.Back, "Back in Files", ::navigateBack)
                Text(
                    if (selection.isNotEmpty()) "${selection.size} selected" else target?.let { location?.nameFor(it) } ?: "Files",
                    Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
                if (target != null && selection.isNotEmpty()) {
                    Tool(Mark.Close, "Exit selection", { selection = emptySet() })
                } else {
                    if (target != null) Tool(if (searchActive) Mark.Close else Mark.Search,
                        if (searchActive) "Close search" else "Search this folder", {
                            searchActive = !searchActive
                            if (!searchActive) { query = ""; scanQuery = null }
                        })
                    if (target != null) Tool(
                        if (hidden) Mark.EyeOff else Mark.Eye,
                        if (hidden) "Hide hidden files" else "Show hidden files",
                        {
                            hidden = !hidden
                            scan = null
                            selection = emptySet()
                        },
                    )
                    Box {
                        Tool(Mark.More, "Files options", { options = true })
                        DropdownMenu(options, { options = false }) {
                            if (target != null) DropdownMenuItem(text = { Text("Files home") }, onClick = { options = false; home() })
                            DropdownMenuItem(text = { Text("Go to path") }, enabled = locations.isNotEmpty(),
                                onClick = { options = false; pathIssue = null; pathDialog = true })
                            DropdownMenuItem(text = { Text("Storage locations") }, enabled = locations.isNotEmpty(),
                                onClick = { options = false; locationPicker = true })
                            DropdownMenuItem(text = { Text("Transfers") }, onClick = { options = false; showTransfers = true })
                            if (target != null) {
                                DropdownMenuItem(text = { Text("Sort & display") }, onClick = { options = false; sortDialog = true })
                                DropdownMenuItem(text = { Text("Properties and permissions") }, enabled = currentPage != null,
                                    onClick = { options = false; info = FileInspection(target, permissions = true) })
                            }
                        }
                    }
                }
            }

            MotionDestination(target, direction, modifier = Modifier.weight(1f).fillMaxWidth()) {
                directoryStates.SaveableStateProvider(directoryKey) {
                    if (target == null) {
                        NexoraRefreshBox(catalogRefreshing, ::pullRefresh, Modifier.fillMaxSize(), enabled = pullEnabled) {
                            LiveFilesHome(
                                server = serverName,
                                catalog = catalog,
                                issue = catalogIssue,
                                favorites = localHistory.favorites,
                                recents = localHistory.recent,
                                onRetry = ::pullRefresh,
                                open = ::open,
                                showInfo = { info = FileInspection(it) },
                                toggleFavorite = { bookmark -> saveHistory { history.toggle(bookmark) } },
                                clearRecent = { saveHistory { history.clearRecent() } }
                            )
                        }
                    } else {
                        Column(Modifier.fillMaxSize()) {
                            if (selection.isEmpty()) {
                                Crumbs(
                                    path = location?.absolutePath(target) ?: "/" + target.path,
                                    go = { path ->
                                        if (canList) try {
                                            open(SftpPathPolicy.targetFor(path, locations))
                                        } catch (failure: LiveFilesFailure) { notice(fileMessage(failure)) }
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
                            }
                            if (clipboard.isNotEmpty() || adminClipboard != null) {
                                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                    val count = if (adminClipboard != null) 1 else clipboard.size
                                    val move = if (adminClipboard != null) adminClipboardMove else cut
                                    val canPaste = if (adminClipboard != null) adminFolder else
                                        writable || adminFolder && clipboard.size == 1 && clipboard.single() in clipboardEntries
                                    Text("$count to ${if (move) "move" else "copy"}", Modifier.weight(1f),
                                        style = MaterialTheme.typography.labelMedium)
                                    MotionTextButton(enabled = management && canPaste && !changing,
                                        onClick = { pasteHere(target) }) { Text("Paste here") }
                                    Tool(Mark.Close, "Cancel clipboard", { clipboard = emptyList(); adminClipboard = null })
                                }
                            }

                            when {
                                currentPage != null && (!foreground || location == null || currentCatalogIssue != null || currentBrowseIssue != null) -> {
                                    val issue = currentBrowseIssue ?: currentCatalogIssue
                                    val status = issue?.let(::fileMessage) ?: if (location == null) "Storage location unavailable" else null
                                    LiveFilesStatus(listOfNotNull("Cached folder", status).joinToString(" · "), ::pullRefresh)
                                }
                                currentPage != null && !freshPage && !folderRefreshing -> LinearProgressIndicator(Modifier.fillMaxWidth())
                            }
                            when {
                                currentPage != null -> {
                                    if (selection.isEmpty() && (scanQuery == null || scan != null)) LiveFolderToolbar(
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
                                    if (searchActive && selection.isEmpty()) {
                                        LiveFolderSearch(query) {
                                            query = it
                                            scanQuery = null
                                            selection = emptySet()
                                        }
                                        if (query.isNotBlank() && scanQuery == null && contentAllowed) {
                                            MotionTextButton(onClick = { scanQuery = query.trim() }) { Text("Search subfolders") }
                                        }
                                    }
                                    if (scanQuery != null) {
                                        Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                            Text(when {
                                                scanIssue != null -> requireNotNull(scanIssue)
                                                scan == null -> "Searching subfolders…"
                                                scan?.partial == true -> "Partial results · Search limit or unreadable folders"
                                                else -> "Subfolder search results"
                                            }, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                            io.nexora.mock.design.MotionTextButton(onClick = { scanQuery = null; selection = emptySet() }) {
                                                Text(if (scan == null) "Cancel" else "Clear")
                                            }
                                        }
                                    }
                                    if (selection.isNotEmpty()) LiveSelectionToolbar(
                                        selection.size,
                                        contentAllowed && selectedDownloads.isNotEmpty() &&
                                            selectedDownloads.size == selection.size && selectedDownloads.all { it.entry.kind in setOf(RemoteEntryKind.File, RemoteEntryKind.Directory) },
                                        selectAll = { selection = currentEntries.mapTo(mutableSetOf()) { FileTarget(target.locationId, it.path) } },
                                        deselectAll = { selection = emptySet() },
                                        download = { download(selectedDownloads) },
                                        copy = if (management) {{ queueClipboard(selection.toList(), false) }} else null,
                                        cut = if (mutableRows) {{ queueClipboard(selection.toList(), true) }} else null,
                                        delete = if ((mutableRows || selectedDownloads.size == 1) && selectedDownloads.size == selection.size &&
                                            selectedDownloads.all(::canDelete)) {{ requestDelete(selectedDownloads) }} else null,
                                        permissions = if (management) {{
                                            if (selection.size == 1) info = FileInspection(selection.single(), permissions = true)
                                            else batchMode = selection.toList()
                                        }} else null,
                                    )
                                    NexoraRefreshBox(folderRefreshing || catalogRefreshing, ::pullRefresh,
                                        modifier = Modifier.weight(1f), enabled = pullEnabled) {
                                        key(target) {
                                            LiveDirectory(
                                                entries = currentEntries,
                                                locationId = target.locationId,
                                                grid = grid,
                                                favorites = favoriteTargets,
                                                writable = mutableRows,
                                                canRename = mutableRows,
                                                hasMore = currentPage.nextCursor != null,
                                                loadingMore = loadMore == currentPage.nextCursor && loadMore != null && pagingIssue == null,
                                                pagingMessage = pagingIssue?.let(::fileMessage),
                                                onMore = {
                                                    if (pagingIssue != null) pullRefresh()
                                                    else loadMore = currentPage.nextCursor
                                                },
                                                open = ::open,
                                                showInfo = { info = FileInspection(it) },
                                                toggleFavorite = { bookmark -> saveHistory { history.toggle(bookmark) } },
                                                rename = { fileTarget, name -> change = NameChange(fileTarget, name) },
                                                download = if (contentAllowed) {{ file, entry -> download(listOf(LiveDownload(file, entry))) }} else null,
                                                preview = if (contentAllowed) {{ file, entry -> preview = LiveDownload(file, entry) }} else null,
                                                selected = selection,
                                                toggleSelection = { file -> selection = if (file in selection) selection - file else selection + file },
                                                copyPath = ::copyPath,
                                                onAction = ::fileAction,
                                                writableOperations = management,
                                                isCurrent = freshPage && (scanQuery == null || scan != null),
                                                searchActive = searchActive,
                                                thumbnailFor = if (contentAllowed) {{ file, entry -> thumbnails.get(client, file, entry) }} else null,
                                                canAdminister = ::canAdminister,
                                                canDelete = { file, entry -> canDelete(LiveDownload(file, entry)) },
                                            )
                                        }
                                    }
                                }
                                else -> NexoraRefreshBox(folderRefreshing || catalogRefreshing, ::pullRefresh,
                                    modifier = Modifier.weight(1f), enabled = pullEnabled) {
                                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                                        when {
                                            currentCatalogIssue != null -> LiveFilesStatus(fileMessage(currentCatalogIssue), ::pullRefresh)
                                            catalog == null -> LiveFilesStatus("Finding server storage…")
                                            location == null -> LiveFilesStatus("This storage location is unavailable.", ::pullRefresh)
                                            currentBrowseIssue != null -> LiveFilesStatus(fileMessage(currentBrowseIssue), ::pullRefresh)
                                            else -> LiveFilesStatus("Loading folder…")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if ((writable || adminCreate) && target != null && selection.isEmpty()) {
            MotionFloatingActionButton(
                onClick = { if (!changing) addMenu = true },
                shape = RoundedCornerShape(17.dp),
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp).semantics {
                    contentDescription = "Add to folder"
                }
            ) { Glyph(Mark.Plus) }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
    }

    if (locationPicker) {
        LiveLocationPicker(locations, target?.locationId, "Storage locations", dismiss = { locationPicker = false }) { selected ->
            locationPicker = false
            open(FileTarget(selected.id))
        }
    }

    if (addMenu && target != null && (writable || adminCreate)) NexoraBottomSheet(onDismissRequest = { addMenu = false }) {
        DropdownMenuItem(text = { Text("New folder") }, leadingIcon = { Glyph(Mark.Folder) },
            onClick = { addMenu = false; change = NameChange(target, administrator = !writable, reviewedEntry = currentPage?.directory) })
        DropdownMenuItem(text = { Text("New file") }, leadingIcon = { Glyph(Mark.File) }, enabled = management,
            onClick = { addMenu = false; change = NameChange(target, file = true, administrator = !writable, reviewedEntry = currentPage?.directory) })
        DropdownMenuItem(text = { Text("Upload files") }, leadingIcon = { Glyph(Mark.Transfer) }, enabled = management && writable,
            onClick = { addMenu = false; upload(target) })
        DropdownMenuItem(text = { Text("Upload folder") }, leadingIcon = { Glyph(Mark.Transfer) }, enabled = management && writable,
            onClick = { addMenu = false; uploadFolder(target) })
        if (clipboard.isNotEmpty() || adminClipboard != null) DropdownMenuItem(text = { Text("Paste here") },
            leadingIcon = { Glyph(Mark.Link) },
            enabled = management && if (adminClipboard != null) adminFolder else
                writable || adminFolder && clipboard.size == 1 && clipboard.single() in clipboardEntries,
            onClick = { addMenu = false; pasteHere(target) })
    }

    if (sortDialog) {
        LiveSortDialog(order, descending, { order = it }, { descending = it }, foldersFirst,
            { foldersFirst = it }, { sortDialog = false })
    }

    if (pathDialog) LivePathDialog(location?.let { base -> target?.let(base::absolutePath) } ?: "/",
        pathIssue, { pathDialog = false }) { path ->
        scope.launch {
            try {
                val destination = SftpPathPolicy.targetFor(path, locations)
                val entry = client.stat(destination)
                if (!entry.directory) throw LiveFilesFailure("invalid_path", "This path is not a folder.")
                pathDialog = false
                open(destination)
            } catch (failure: LiveFilesFailure) {
                pathIssue = fileMessage(failure)
                disconnected(failure)
            }
        }
    }
    preview?.takeIf { contentAllowed }?.let { active ->
        LivePreview(client, active.target, active.entry, onOpened = {
            saveHistory { history.record(LiveBookmark(active.target, active.entry.name, false)) }
        }, dismiss = { preview = null })
    }

    if (selectedInfo != null) {
        LiveInfoDialog(
            client = client,
            target = selectedInfo.target,
            location = locations.firstOrNull { it.id == selectedInfo.target.locationId },
            ready = foreground && catalog != null && catalogIssue == null,
            dismiss = { info = null },
            onFailure = ::disconnected,
            permissions = selectedInfo.permissions,
            onChanged = ::refresh,
            administrator = adminAvailable && management,
            onAdministrator = { request ->
                info = null
                prepareAdmin(request)
            },
            onLoaded = { entry ->
                val name = locations.firstOrNull { it.id == selectedInfo.target.locationId }?.nameFor(selectedInfo.target) ?: entry.name
                saveHistory { history.record(LiveBookmark(selectedInfo.target, name, entry.directory)) }
            }
        )
    }

    adminEntry?.let { item ->
        if (canAdminister(item.target, item.entry)) NexoraBottomSheet(onDismissRequest = { adminEntry = null }) {
            fun clipboard(move: Boolean) {
                adminEntry = null
                clipboard = emptyList()
                adminClipboard = item
                adminClipboardMove = move
                notice(if (move) "Select a destination for the administrator move."
                    else "Select a destination for the administrator copy.")
            }
            DropdownMenuItem(text = { Text("Rename") }, onClick = {
                adminEntry = null
                change = NameChange(item.target, item.entry.name, administrator = true, reviewedEntry = item.entry)
            })
            DropdownMenuItem(text = { Text("Copy") }, onClick = { clipboard(false) })
            DropdownMenuItem(text = { Text("Move") }, onClick = { clipboard(true) })
            DropdownMenuItem(text = { Text("Manage permissions") }, onClick = {
                adminEntry = null
                info = FileInspection(item.target, permissions = true)
            })
        }
    }
    adminReview?.takeIf { foreground && adminAvailable && management }?.let { request ->
        AdminFileReview(request, client.administratorAccount, dismiss = { adminReview = null }) {
            adminReview = null
            val exchange = AdminFilesPassword()
            adminPassword = exchange
            changing = true
            scope.launch {
                try {
                    val accepted = client.submitAdmin(request, exchange::receive)
                    currentCoroutineContext().ensureActive()
                    if (request.change.operation == AdminFileOperation.Move && accepted.state in setOf("queued", "running", "succeeded")) {
                        adminClipboard = null
                        clipboard = clipboard - request.change.target
                    }
                    refresh()
                    val deleting = request.change.operation == AdminFileOperation.Delete
                    if (!deleting && accepted.state != "succeeded") showTransfers = true
                    notice(when (accepted.state) {
                        "succeeded" -> if (deleting) "Deleted." else "Administrator operation completed."
                        "failed", "interrupted" -> accepted.message ?: "Administrator operation needs attention."
                        else -> if (deleting) "Deletion queued." else "Administrator request accepted."
                    })
                } catch (failure: LiveFilesFailure) {
                    disconnected(failure)
                    if (failure.code == "unconfirmed") {
                        adminClipboard = null
                        clipboard = emptyList()
                        showTransfers = true
                    }
                    notice(fileMessage(failure))
                } finally {
                    exchange.answer(null)
                    adminPassword = null
                    changing = false
                }
            }
        }
    }
    adminPassword?.let { exchange ->
        val awaiting by exchange.awaiting.collectAsStateWithLifecycle()
        if (foreground && awaiting) BackupAdministratorDialog(client.administratorAccount, exchange::answer, purpose = "Files operation")
    }

    extractConflict?.let { item ->
        LiveConflictDialog(item.entry.name.dropLast(4), dismiss = { extractConflict = null }, allowReplace = false) { policy ->
            extractConflict = null
            extractZip(item, policy)
        }
    }

    conflict?.let { pending ->
        LiveConflictDialog(pending.sources.firstOrNull()?.path?.substringAfterLast('/').orEmpty(),
            dismiss = { conflict = null }) { policy ->
            conflict = null
            paste(pending, policy)
        }
    }
    if (delete.isNotEmpty()) LiveDeleteDialog(delete.map { item ->
        locations.firstOrNull { it.id == item.target.locationId }?.absolutePath(item.target) ?: item.entry.name
    }, changing, dismiss = { delete = emptyList() }) {
        if (!changing && management) {
            val items = delete
            val administratorCandidate = items.singleOrNull()?.takeIf { canAdminister(it.target, it.entry) }
            changing = true
            scope.launch {
                var administratorRequired = false
                val failures = mutableListOf<String>()
                var queued = 0
                var unknown = false
                try {
                    for (item in items) {
                        try {
                            val accepted = client.enqueueDelete(item.target, item.entry)
                            if (accepted.jobId != null) queued++
                        } catch (failure: LiveFilesFailure) {
                            disconnected(failure)
                            if (failure.code == "unconfirmed") {
                                unknown = true
                                break
                            }
                            if (failure.code == "delete_requires_administrator" && item == administratorCandidate) {
                                administratorRequired = true
                                break
                            }
                            failures += "${item.entry.name} · ${fileMessage(failure)}"
                            if (failure.code == "disconnected") break
                        }
                    }
                    delete = emptyList()
                    selection = emptySet()
                    if (queued > 0 || unknown) showTransfers = true
                    refresh()
                    val report = listOfNotNull(
                        queued.takeIf { it > 0 }?.let { "$it queued for permanent deletion" },
                        "Deletion acceptance unconfirmed · check Transfers".takeIf { unknown },
                        failures.firstOrNull(),
                    )
                    if (report.isNotEmpty()) notice(report.joinToString(" · "))
                } finally { changing = false }
                if (administratorRequired && administratorCandidate != null) {
                    prepareAdmin(AdminFileChange(AdminFileOperation.Delete, administratorCandidate.target,
                        administratorCandidate.entry))
                }
            }
        }
    }
    if (batchMode.isNotEmpty()) LiveBatchModeDialog(batchMode.size, changing, dismiss = { batchMode = emptyList() }) { mode ->
        if (!changing && management) {
            val targets = batchMode
            changing = true
            scope.launch {
                var completed = 0
                val failures = mutableListOf<String>()
                try {
                    for (item in targets) {
                        try {
                            val current = client.diagnostics(item)
                            val bits = current.mode ?: throw LiveFilesFailure("unsupported", "Could not verify existing mode.")
                            if (!current.canChmod) throw LiveFilesFailure("permission_denied", current.message ?: "Linux denied this permission change.")
                            client.chmod(item, mode or (bits and 0xE00))
                            completed++
                        } catch (failure: LiveFilesFailure) {
                            failures += "${item.path.substringAfterLast('/')} · ${fileMessage(failure)}"
                            disconnected(failure)
                            if (failure.code == "disconnected") break
                        }
                    }
                    batchMode = emptyList()
                    selection = emptySet()
                    refresh()
                    notice(if (failures.isEmpty()) "$completed permissions updated"
                        else "$completed updated · ${failures.first()}")
                } finally { changing = false }
            }
        }
    }
    if (showTransfers) LiveTransferQueue(client, ready = foreground && catalog != null && currentCatalogIssue == null, dismiss = {
        showTransfers = false
        refresh()
    }, onUpdate = ::refresh)
    edit?.let { item ->
        LiveTextEditor(client, item, dismiss = { edit = null }, onSaved = { edit = null; refresh(); notice("File saved.") })
    }

    change?.let { request ->
        val submitAllowed = target?.locationId == request.target.locationId && when {
            request.administrator -> if (request.originalName == null) adminCreate else adminFolder
            request.originalName == null -> writable && (!request.file || management)
            else -> mutableRows
        }
        LiveNameDialog(
            originalName = request.originalName,
            busy = changing,
            writable = submitAllowed,
            error = changeError,
            onEdit = { changeError = null },
            dismiss = { change = null },
            createFile = request.file,
        ) { name ->
            if (!changing && submitAllowed) {
                if (request.administrator) {
                    val operation = when {
                        request.originalName != null -> AdminFileOperation.Rename
                        request.file -> AdminFileOperation.CreateFile
                        else -> AdminFileOperation.CreateFolder
                    }
                    change = null
                    prepareAdmin(AdminFileChange(operation, request.target, request.reviewedEntry, name = name))
                    return@LiveNameDialog
                }
                changing = true
                scope.launch {
                    try {
                        if (request.originalName == null) {
                            if (request.file) client.createFile(request.target, name) else client.mkdir(request.target, name)
                        } else {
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
                        notice(if (request.originalName != null) "Renamed" else if (request.file) "File created" else "Folder created")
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

private fun sortedFiles(entries: List<LiveEntry>, order: FileOrder, descending: Boolean): List<LiveEntry> {
    val names = compareBy<LiveEntry> { it.name.lowercase(java.util.Locale.ROOT) }.thenBy { it.path }
    val comparator = when (order) {
        FileOrder.Name -> names
        FileOrder.Size -> compareBy<LiveEntry> { it.sizeBytes }.then(names)
        FileOrder.Modified -> compareBy<LiveEntry> { it.modifiedMs }.then(names)
        FileOrder.Type -> compareBy<LiveEntry> { it.name.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT) }.then(names)
    }
    return entries.sortedWith(if (descending) comparator.reversed() else comparator)
}
