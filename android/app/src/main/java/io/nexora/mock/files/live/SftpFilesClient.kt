package io.nexora.mock.files.live

import io.nexora.mock.StorageUiState
import io.nexora.mock.auth.Pairing
import io.nexora.mock.ssh.*
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** One serialized channel per device-unlocked pairing. The Terminal owns a separate channel. */
internal class SftpFilesClient(
    val sessionId: String,
    val pairing: Pairing,
    private val transport: SshTransport,
    private val access: () -> Boolean,
    private val storage: () -> StorageUiState,
    override val phoneTransfers: PhoneTransferQueue? = null,
    private val receipts: ServerFileReceipts? = null,
) : FilesDataSource, Closeable {
    override val supportsContent = true
    override val administratorAccount get() = pairing.ssh?.username
    private val transfers = MutableStateFlow<List<LiveFileJob>>(emptyList())
    override val localTransfers = phoneTransfers?.jobs ?: transfers.asStateFlow()
    override fun recordTransfer(transfer: LiveFileJob) {
        if (!closed) transfers.update { current -> (listOf(transfer) + current.filterNot { it.id == transfer.id }).take(20) }
    }
    @Volatile override var supportsManagement = false
        private set
    private var liveMounts = emptyMap<String, SshMount>()
    private val knownMountPaths = mutableSetOf<String>()
    private val lock = Mutex()
    private val adminLock = Mutex()
    private val connectionLock = Any()
    @Volatile private var closed = false
    @Volatile private var paused = false
    private var attempt: SshConnectAttempt? = null
    private var adminAttempt: SshConnectAttempt? = null
    private var connection: SftpConnection? = null
    private var connectedHome: String? = null
    private var homeFilesystem: Long? = null
    private data class CachedDirectory(val page: LivePage, val at: Long)
    private val directories = LinkedHashMap<FileTarget, CachedDirectory>(16, .75f, true)
    @Volatile private var catalog: LiveCatalog? = null

    override fun cachedLocations(): LiveCatalog? = catalog.takeIf { !closed && access() }

    override fun cached(target: FileTarget, order: FileOrder, descending: Boolean, hidden: Boolean): LivePage? {
        if (closed || !access()) return null
        val snapshot = synchronized(directories) { directories[target] } ?: return null
        if (System.nanoTime() - snapshot.at > 300_000_000_000L) return null
        return snapshot.page.filtered(order, descending, hidden).copy(writable = false, canRename = false)
    }

    override suspend fun locations(): LiveCatalog = remote { channel ->
        val serverMounts = try {
            channel.files("mounts").sshMounts().also { supportsManagement = it.any { mount -> mount.path == "/" } }
        } catch (failure: SftpFailure) {
            if (failure.kind != SftpFailure.Kind.UNSUPPORTED) throw failure
            supportsManagement = false
            emptyList()
        }
        liveMounts = serverMounts.associateBy(SshMount::path)
        knownMountPaths += liveMounts.keys
        val rootMount = liveMounts["/"]
        val root = LiveLocation(ROOT, "Root filesystem", "/", rootMount?.filesystem.orEmpty(), null, null, null, true, true,
            filesystemReadOnly = rootMount?.readOnly ?: filesystem(channel, "/")?.readOnly, mountId = rootMount?.id)
        val home = connectedHome
        val personal = home?.let {
            val mount = liveMounts.values.filter { row -> SftpPathPolicy.beneath(it, row.path) }.maxByOrNull { row -> row.path.length }
            LiveLocation(HOME, "Home", it, mount?.filesystem.orEmpty(), null, null, null, mount?.readOnly ?: (homeFilesystem == null),
                true, isHome = true, filesystemReadOnly = mount?.readOnly ?: filesystem(channel, it)?.readOnly, mountId = mount?.id)
        }
        val recorded = storage().mountedLocations()
        knownMountPaths += recorded.map(LiveLocation::mountPath)
        val volumes = if (!supportsManagement) recorded else serverMounts
            .filter { isStorageShortcut(it, home) }
            .map { mount ->
                val item = recorded.firstOrNull { it.mountPath == mount.path }
                (item ?: LiveLocation(
                    UUID.nameUUIDFromBytes(("mount|" + mount.path).toByteArray(Charsets.UTF_8)).toString(),
                    mount.path.substringAfterLast('/'), mount.path, mount.filesystem, null, null, null, mount.readOnly, false,
                )).copy(readOnly = mount.readOnly, filesystemReadOnly = mount.readOnly, mountId = mount.id)
            }
        val quick = catalog?.quickAccess ?: if (home == null) emptyList() else quickNames.mapNotNull { name ->
            val path = absoluteChild(home, name)
            if (runCatching { channel.lstat(path).kind == SftpKind.Directory && channel.realpath(path) == path }.getOrDefault(false)) {
                LiveShortcut(name, FileTarget(HOME, name))
            } else null
        }
        LiveCatalog(listOfNotNull(root, personal) + volumes, quick).also { checkAccess(); catalog = it }
    }

    override suspend fun list(target: FileTarget, order: FileOrder, descending: Boolean, hidden: Boolean, cursor: String?): LivePage =
        remote { channel ->
            require(cursor == null)
            val location = location(target)
            val path = checkedPath(channel, location, target)
            val directory = channel.lstat(path)
            if (directory.kind != SftpKind.Directory) throw LiveFilesFailure("not_directory", "This item is not a directory.")
            val entries = channel.list(path).mapNotNull { entry ->
                if (!visibleSftpName(entry.name)) return@mapNotNull null
                val relative = child(target.path, entry.name)
                val absolute = absoluteChild(path, entry.name)
                if (!SftpPathPolicy.allowed(absolute) && absolute !in setOf("/dev", "/proc", "/sys")) return@mapNotNull null
                entry.attributes.asEntry(entry.name, relative).let {
                    if (SftpPathPolicy.allowed(absolute)) it else it.copy(directory = false, kind = RemoteEntryKind.Other)
                }
            }
            val fs = filesystem(channel, path)
            val details = if (supportsManagement) inspect(channel, path) else null
            val writable = details?.canWrite ?: (homePath(path) && isWritableHome(directory, fs))
            val page = LivePage(directory.asEntry(path.substringAfterLast('/').ifEmpty { location.name }, target.path), entries,
                nextCursor = null, writable = writable, canRename = supportsManagement && writable,
                filesystemReadOnly = details?.readOnly ?: fs?.readOnly)
            checkAccess()
            synchronized(directories) {
                if (!closed) {
                    directories[target] = CachedDirectory(page, System.nanoTime())
                    var retained = directories.values.sumOf { it.page.entries.size }
                    while (directories.size > 16 || retained > 16_000) {
                        retained -= requireNotNull(directories.remove(directories.keys.first())).page.entries.size
                    }
                }
            }
            if (target.locationId == HOME && target.path.isEmpty()) {
                val shortcuts = entries.filter { it.directory && it.name in quickNames }
                    .map { LiveShortcut(it.name, FileTarget(HOME, it.path)) }
                checkAccess()
                catalog = catalog?.copy(quickAccess = shortcuts)
            }
            page.filtered(order, descending, hidden)
        }

    override suspend fun stat(target: FileTarget): LiveEntry = remote { channel ->
        val location = location(target)
        val path = checkedPath(channel, location, target, linkMetadata = true)
        val attrs = channel.lstat(path)
        val destination = if (attrs.kind == SftpKind.Link) {
            try {
                channel.linkTarget(path).takeIf { it.length <= 4096 && it.none(Char::isISOControl) }
            } catch (failure: SftpFailure) {
                if (failure.kind == SftpFailure.Kind.CONNECTION) throw failure
                null
            }
        } else null
        attrs.asEntry(path.substringAfterLast('/').ifEmpty { location.name }, target.path).copy(linkTarget = destination)
    }

    override suspend fun copyTo(target: FileTarget, expected: LiveEntry, output: OutputStream,
        limit: Long, progress: (Long, Long) -> Unit) {
        val caller = currentCoroutineContext()
        remote { channel ->
            val location = location(target)
            val path = checkedPath(channel, location, target)
            if (supportsManagement) inspect(channel, path)
            val before = channel.lstat(path)
            val size = before.size
            if (size == null || size > limit || limit <= 0) {
                throw LiveFilesFailure("size_limit", "The file size is unavailable or exceeds this operation’s limit.")
            }
            if (before.kind != SftpKind.File || !expected.sizeKnown || expected.sizeBytes != size ||
                before.modifiedSeconds?.times(1_000) != expected.modifiedMs || expected.modifiedMs <= 0) changedFile()
            var total = 0L
            val buffer = ByteArray(64 * 1024)
            try {
                channel.read(path) { input ->
                    progress(0, size)
                    while (true) {
                        caller.ensureActive()
                        checkAccess()
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count > size - total) changedFile()
                        output.write(buffer, 0, count)
                        total += count
                        progress(total, size)
                    }
                }
            } finally {
                buffer.fill(0)
            }
            if (total != size || checkedPath(channel, location, target) != path || channel.lstat(path) != before) changedFile()
        }
    }

    override suspend fun exportTo(target: FileTarget, expected: LiveEntry, output: OutputStream, limit: Long,
        progress: (Long, Long) -> Unit) {
        val caller = currentCoroutineContext()
        remote { channel ->
            val location = location(target)
            val root = checkedPath(channel, location, target)
            if (!expected.directory || target.path.isEmpty()) {
                throw LiveFilesFailure("protected", "Choose a folder within the location to export.")
            }
            val rootAttrs = channel.lstat(root)
            if (rootAttrs.kind != SftpKind.Directory || rootAttrs.modifiedSeconds?.times(1000) != expected.modifiedMs) changedFile()
            val mount = if (supportsManagement) inspect(channel, root).mountId else null
            val fsId = filesystem(channel, root)?.id?.takeIf { it != 0L }
                ?: throw LiveFilesFailure("unsupported", "The server could not verify the export filesystem.")
            data class Item(val relative: String, val absolute: String, val attributes: SftpAttributes)
            val items = mutableListOf<Item>()
            var total = 0L
            fun discover(path: String, relative: String, depth: Int) {
                caller.ensureActive()
                checkAccess()
                if (depth > 16 || items.size > 4096) throw LiveFilesFailure("size_limit", "This export has too many entries.")
                if (channel.realpath(path) != path || filesystem(channel, path)?.id != fsId ||
                    mount != null && mountFor(path).id != mount) {
                    throw LiveFilesFailure("protected", "Export cannot cross a mount or follow a link.")
                }
                channel.list(path).forEach { row ->
                    if (!visibleSftpName(row.name) || '\\' in row.name || path.length + row.name.length > 2048) {
                        throw LiveFilesFailure("unsupported", "This folder contains a name that cannot be exported safely.")
                    }
                    val full = absoluteChild(path, row.name)
                    val name = child(relative, row.name)
                    if (!SftpPathPolicy.allowed(full) || row.attributes.kind !in setOf(SftpKind.File, SftpKind.Directory)) {
                        throw LiveFilesFailure("protected", "The export contains a protected entry, link or special file.")
                    }
                    if (items.size >= 4096) throw LiveFilesFailure("size_limit", "This export has too many entries.")
                    items += Item(name, full, row.attributes)
                    if (row.attributes.kind == SftpKind.Directory) discover(full, name, depth + 1)
                    else {
                        val size = row.attributes.size ?: throw LiveFilesFailure("size_limit", "A file size is unavailable.")
                        if (size > limit - total) throw LiveFilesFailure("size_limit", "This folder exceeds the download limit.")
                        total += size
                    }
                }
            }
            discover(root, "", 0)
            var downloaded = 0L
            val buffer = ByteArray(64 * 1024)
            val zipStream = object : java.io.FilterOutputStream(output) {
                override fun close() = flush()
                override fun write(bytes: ByteArray, start: Int, length: Int) = out.write(bytes, start, length)
            }
            try {
                ZipOutputStream(zipStream).use { zip ->
                    progress(0, total)
                    for (item in items) {
                        caller.ensureActive()
                        checkAccess()
                        val current = channel.lstat(item.absolute)
                        if (current != item.attributes || channel.realpath(item.absolute) != item.absolute ||
                            mount != null && mountFor(item.absolute).id != mount) changedFile()
                        val directory = current.kind == SftpKind.Directory
                        val entry = ZipEntry(item.relative + if (directory) "/" else "")
                        current.modifiedSeconds?.let { entry.time = it * 1000 }
                        zip.putNextEntry(entry)
                        if (!directory) {
                            val size = current.size ?: changedFile()
                            var received = 0L
                            channel.read(item.absolute) { input ->
                                while (true) {
                                    caller.ensureActive()
                                    checkAccess()
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    if (count > size - received) changedFile()
                                    zip.write(buffer, 0, count)
                                    received += count
                                    downloaded += count
                                    progress(downloaded, total)
                                }
                            }
                            if (received != size || channel.lstat(item.absolute) != current) changedFile()
                        }
                        zip.closeEntry()
                    }
                    if (channel.lstat(root) != rootAttrs) changedFile()
                    if (supportsManagement) inspect(channel, root)
                }
            } finally {
                buffer.fill(0)
            }
        }
    }

    override suspend fun scan(target: FileTarget, query: String?, hidden: Boolean): LiveScan {
        val caller = currentCoroutineContext()
        return remote { channel ->
            val location = location(target)
            val initial = checkedPath(channel, location, target)
            val initialMount = if (supportsManagement) inspect(channel, initial).mountId else null
            val device = filesystem(channel, initial)?.id?.takeIf { it != 0L }
                ?: throw LiveFilesFailure("unsupported", "The server could not identify this filesystem.")
            val pending = ArrayDeque<Pair<FileTarget, Int>>().apply { add(target to 0) }
            val matches = mutableListOf<LiveEntry>()
            var bytes = 0L
            var count = 0
            var folders = 0
            var partial = false
            val started = System.nanoTime()
            while (pending.isNotEmpty()) {
                caller.ensureActive()
                checkAccess()
                if (folders++ >= 64 || count >= 4096 || System.nanoTime() - started >= 8_000_000_000L) {
                    partial = true
                    break
                }
                val (directory, depth) = pending.removeFirst()
                val path = try {
                    checkedPath(channel, location, directory)
                } catch (failure: LiveFilesFailure) {
                    if (directory == target || failure.code == "disconnected") throw failure
                    partial = true
                    continue
                } catch (failure: SftpFailure) {
                    if (directory == target || failure.kind == SftpFailure.Kind.CONNECTION) throw failure
                    partial = true
                    continue
                }
                if (initialMount != null && mountFor(path).id != initialMount || filesystem(channel, path)?.id != device) {
                    partial = true
                    continue
                }
                val entries = try {
                    channel.list(path)
                } catch (failure: SftpFailure) {
                    if (directory == target || failure.kind == SftpFailure.Kind.CONNECTION) throw failure
                    partial = true
                    continue
                }
                for (entry in entries) {
                    caller.ensureActive()
                    if (++count > 4096) {
                        partial = true
                        break
                    }
                    if (!visibleSftpName(entry.name) || !SftpPathPolicy.allowed(absoluteChild(path, entry.name))) {
                        partial = true
                        continue
                    }
                    if (!hidden && entry.name.startsWith('.')) continue
                    val relative = child(directory.path, entry.name)
                    if (query != null && entry.name.contains(query, ignoreCase = true)) {
                        if (matches.size < 250) matches.add(entry.attributes.asEntry(entry.name, relative))
                        else partial = true
                    }
                    when (entry.attributes.kind) {
                        SftpKind.Directory -> if (depth < 8) pending.add(FileTarget(target.locationId, relative) to depth + 1)
                            else { partial = true }
                        SftpKind.File -> {
                            val size = entry.attributes.size
                            if (size == null || size > Long.MAX_VALUE - bytes) partial = true
                            else bytes += size
                        }
                        else -> Unit
                    }
                }
            }
            LiveScan(matches, bytes, partial)
        }
    }

    override suspend fun diagnostics(target: FileTarget): LiveFileAccess = remote { channel ->
        val path = absolute(target)
        if (supportsManagement) inspect(channel, path) else {
            val attrs = channel.lstat(path)
            LiveFileAccess(username = pairing.ssh?.username, ownerUid = attrs.uid, groupGid = attrs.gid,
                mode = attrs.permissions?.and(4095), readOnly = filesystem(channel, path)?.readOnly,
                message = "Enable the Nexora Files helper for Linux access diagnostics.")
        }
    }

    override suspend fun adminAvailable(): Boolean =
        supportsManagement && receipts != null && try {
            adminRequest { attempt ->
                adminFileReply(transport.filesAdminCapabilities(pairing, attempt, ::allowed)).opt("adminAvailable") == true
            }
        } catch (_: SshUpdateUnavailable) {
            false
        } catch (_: LiveFilesFailure) {
            false
        }

    override suspend fun prepareAdmin(change: AdminFileChange): AdminFileRequest = remote { channel ->
        val location = location(change.target)
        val source = checkedPath(channel, location, change.target)
        val attrs = channel.lstat(source)
        val creation = change.operation in setOf(AdminFileOperation.CreateFolder, AdminFileOperation.CreateFile)
        val eligible = if (creation) adminCreationParent(source) else adminFolderPath(source)
        if (attrs.kind !in setOf(SftpKind.Directory, SftpKind.File) || !eligible) throw protectedAdmin()
        change.entry?.let { expected ->
            if (attrs.asEntry(expected.name, expected.path) != expected) changedFile()
        }
        val sourceMount = writableAdminMount(source)
        val evidence = inspect(channel, source)
        val identity = evidence.identity ?: changedFile()
        if (change.expectedIdentity != null && change.expectedIdentity != identity) changedFile()

        when (change.operation) {
            AdminFileOperation.GrantRoot -> {
                if (location.system || location.isHome || source != sourceMount.path || evidence.canWrite) throw protectedAdmin()
                AdminFileRequest(change, source, sourceMount.id)
            }
            AdminFileOperation.CreateFolder, AdminFileOperation.CreateFile -> {
                if (attrs.kind != SftpKind.Directory) changedFile()
                val path = newAbsoluteChild(source, requireNotNull(change.name))
                val mount = writableAdminMount(path)
                if (!adminItemPath(path) || mount.id != sourceMount.id || path == mount.path) throw protectedAdmin()
                AdminFileRequest(change, path, sourceMount.id, parentIdentity = identity)
            }
            else -> {
                if (!adminItemPath(source) || source == sourceMount.path) throw protectedAdmin()
                val destinationParent = when (change.operation) {
                    AdminFileOperation.Rename -> parentPath(source)
                    AdminFileOperation.Copy, AdminFileOperation.Move -> {
                        val folder = requireNotNull(change.destinationFolder)
                        checkedPath(channel, location(folder), folder)
                    }
                    else -> null
                }
                val destination = destinationParent?.let { parent ->
                    if (channel.lstat(parent).kind != SftpKind.Directory) changedFile()
                    newAbsoluteChild(parent, change.name ?: source.substringAfterLast('/'), existing = change.name == null)
                }
                val destinationMount = destination?.let(::writableAdminMount)
                if (destination != null && (!adminItemPath(destination) || destination == destinationMount?.path ||
                        destination == source || SftpPathPolicy.beneath(destination, source))) throw protectedAdmin()
                if (destinationMount != null && destinationMount.id != sourceMount.id &&
                    (change.operation == AdminFileOperation.Rename ||
                        change.operation == AdminFileOperation.Move && attrs.kind != SftpKind.File)) {
                    throw LiveFilesFailure("invalid_path", "Administrator folder moves require source and destination on the same mount.")
                }
                AdminFileRequest(change, source, sourceMount.id, identity, destination = destination,
                    destinationMountId = destinationMount?.id)
            }
        }
    }

    override suspend fun submitAdmin(request: AdminFileRequest, onPassword: () -> CharArray?): LiveFileJob =
        adminRequest { attempt ->
            val ledger = receipts ?: throw LiveFilesFailure("helper_required", "Files could not save an administrator receipt.")
            val expected = try {
                ledger.create(request.change.operation.wireName, request.path, request.destination, null, administrator = true)
            } catch (failure: LiveFilesFailure) {
                throw failure
            } catch (_: java.io.IOException) {
                throw LiveFilesFailure("ledger_unavailable", "Files could not save a receipt. No request was sent.")
            }
            var declinedPassword = false
            val result = try {
                val body = transport.filesAdminSubmit(pairing, request.encode(expected.id), attempt, ::allowed) {
                    onPassword().also { declinedPassword = it == null }
                }
                adminFileReply(body).adminFileJob(expected)
                    ?: throw LiveFilesFailure("invalid_response", "The server returned an unexpected administrator receipt.")
            } catch (failure: SshBackupAuthorizationFailure) {
                if (failure.passwordRejected) {
                    ledger.forget(expected.id)
                    throw LiveFilesFailure("authorization_failed",
                        "Incorrect sudo password. Use your Linux account password and try again.")
                }
                if (failure.kind == SshBackupAuthorizationFailure.Kind.CANCELLED && declinedPassword) {
                    ledger.forget(expected.id)
                    throw LiveFilesFailure("authorization_failed", "Administrator authorization was canceled.")
                }
                throw unconfirmedAdmin()
            } catch (failure: LiveFilesFailure) {
                if (failure.code in setOf("invalid_response", "io")) throw unconfirmedAdmin()
                ledger.forget(expected.id)
                throw failure
            } catch (_: SshFailure) {
                throw unconfirmedAdmin()
            }
            try {
                ledger.observe(result)
            } catch (_: java.io.IOException) {
                throw unconfirmedAdmin()
            }
            invalidateListings()
            result
        }

    private fun writableAdminMount(path: String): SshMount =
        mountFor(path).also { mount ->
            if (mount.readOnly) throw LiveFilesFailure("read_only", "The selected filesystem is read-only.")
            if (mount.filesystem !in setOf("btrfs", "ext2", "ext3", "ext4", "f2fs", "xfs", "tmpfs") ||
                (SftpPathPolicy.beneath(path, "/Storage") && mount.path == "/" && path != "/Storage")) {
                throw protectedAdmin()
            }
        }

    private suspend fun <T> adminRequest(operation: (SshConnectAttempt) -> T): T = adminLock.withLock {
        val request = SshConnectAttempt()
        synchronized(connectionLock) {
            checkAccess()
            adminAttempt = request
        }
        try {
            runInterruptible(Dispatchers.IO) {
                checkAccess()
                operation(request)
            }
        } catch (failure: SshFailure) {
            throw translateSsh(failure)
        } finally {
            request.close()
            synchronized(connectionLock) {
                if (adminAttempt === request) adminAttempt = null
            }
        }
    }

    override suspend fun mkdir(parent: FileTarget, name: String): LiveEntry = remote { channel ->
        val path = newChild(parent, name)
        if (supportsManagement) {
            channel.files("mkdir", mountedFields(path))
        } else {
            val parentPath = checkedPath(channel, location(parent), parent)
            if (!homePath(parentPath) || !isWritableHome(channel.lstat(parentPath), filesystem(channel, parentPath))) {
                throw LiveFilesFailure("helper_required", "Enable the Nexora Files helper for safe changes on this mount.")
            }
            checkAccess()
            channel.mkdir(path)
        }
        invalidateListings()
        channel.lstat(path).asEntry(name, child(parent.path, name))
    }

    override suspend fun createFile(parent: FileTarget, name: String) = remote { channel ->
        change(channel, "create", newChild(parent, name))
    }

    override suspend fun rename(target: FileTarget, name: String): LiveEntry = remote { channel ->
        val path = absolute(target)
        val destination = newAbsoluteChild(parentPath(path), name)
        val access = inspect(channel, path)
        val fields = guarded(path, access).put("destination", destination)
            .put("destinationMountId", mountFor(destination).id)
        channel.files("rename", fields)
        invalidateListings()
        channel.lstat(destination).asEntry(name, child(target.path.substringBeforeLast('/', ""), name))
    }

    override suspend fun chmod(target: FileTarget, mode: Int) = remote { channel ->
        require(mode in 0..4095)
        val path = absolute(target)
        val access = inspect(channel, path)
        channel.files("chmod", guarded(path, access).put("mode", mode.toString(8).padStart(4, '0')))
        invalidateListings()
        if (inspect(channel, path).mode != mode) throw LiveFilesFailure("file_changed", "Linux did not retain the requested mode.")
    }

    override suspend fun changeGroup(target: FileTarget, gid: Long) = remote { channel ->
        require(gid in 0..0xffffffffL)
        val path = absolute(target)
        val access = inspect(channel, path)
        channel.files("chown", guarded(path, access).put("ownerGid", gid))
        invalidateListings()
        if (inspect(channel, path).groupGid != gid) throw LiveFilesFailure("file_changed", "Linux did not retain the requested group.")
    }

    override suspend fun transferEndpoint(target: FileTarget, expected: LiveEntry?): TransferEndpoint = remote { channel ->
        val path = absolute(target)
        val details = inspect(channel, path)
        if (expected == null && !details.canWrite) throw LiveFilesFailure("permission_denied", "Linux denied creation in the selected directory.")
        if (expected != null) {
            val actual = channel.lstat(path)
            if (actual.modifiedSeconds?.times(1000) != expected.modifiedMs ||
                actual.size?.let { !expected.sizeKnown || it != expected.sizeBytes } == true ||
                (actual.kind == SftpKind.Directory) != expected.directory) changedFile()
        }
        TransferEndpoint(path, mountFor(path).id, details.identity)
    }

    override suspend fun delete(target: FileTarget) {
        enqueueDelete(target)
    }

    override suspend fun enqueueDelete(target: FileTarget, expected: LiveEntry?): LivePasteResult = remote { channel ->
        val path = absolute(target)
        if (expected != null) {
            val actual = channel.lstat(path)
            if (actual.modifiedSeconds?.times(1000) != expected.modifiedMs ||
                actual.size?.let { expected.sizeKnown && it != expected.sizeBytes } == true) changedFile()
        }
        val details = inspect(channel, path)
        if (!details.canDelete) {
            // No job has been submitted. Only this preflight verdict can offer a new sudo review.
            val code = when {
                details.readOnly == true -> "read_only"
                details.protected -> "protected"
                details.readOnly == false -> "delete_requires_administrator"
                else -> "permission_denied"
            }
            throw LiveFilesFailure(code, details.message ?: "Linux denied deletion of this item.")
        }
        submit(channel, "delete", path, args = guarded(path, details))
    }

    override suspend fun enqueueExtract(target: FileTarget, entry: LiveEntry, conflict: FileConflict): LivePasteResult =
        remote { channel ->
            val path = absolute(target)
            val actual = channel.lstat(path).asEntry(entry.name, entry.path)
            if (actual != entry) changedFile()
            if (actual.kind != RemoteEntryKind.File || !entry.name.endsWith(".zip", ignoreCase = true) ||
                conflict == FileConflict.Replace) {
                throw LiveFilesFailure("invalid_path", "Select a ZIP and a new destination folder.")
            }
            val destination = newAbsoluteChild(parentPath(path), entry.name.dropLast(4))
            val args = guarded(path, inspect(channel, path)).put("destination", destination)
                .put("destinationMountId", mountFor(destination).id).put("conflict", conflict.value)
            submit(channel, "extract", path, destination, args)
        }

    override suspend fun enqueueSize(target: FileTarget): LivePasteResult = remote { channel ->
        val path = absolute(target)
        submit(channel, "size", path, args = guarded(path, inspect(channel, path)))
    }

    override suspend fun sizeJob(id: String): LiveFileJob = readSizeJob("job", id)

    override suspend fun cancelSize(id: String): LiveFileJob = readSizeJob("cancel_size", id)

    private suspend fun readSizeJob(operation: String, id: String): LiveFileJob = remote { channel ->
        channel.files(operation, JSONObject().put("jobId", id)).optJSONObject("job")?.sshJob()
            ?: throw LiveFilesFailure("invalid_response", "The server could not identify the folder size job.")
    }

    override suspend fun enqueueRecursiveGroup(target: FileTarget, gid: Long): LivePasteResult = remote { channel ->
        val path = absolute(target)
        val details = inspect(channel, path)
        if (!details.canChmod || gid !in details.groups) {
            throw LiveFilesFailure("permission_denied", "Select a group belonging to the SSH account.")
        }
        submit(channel, "chown", path, args = guarded(path, details).put("recursive", true).put("ownerGid", gid))
    }

    override suspend fun enqueueRecursiveMode(target: FileTarget, mode: Int, fileMode: Int): LivePasteResult = remote { channel ->
        require(mode in 0..511 && fileMode in 0..511)
        val path = absolute(target)
        val details = inspect(channel, path)
        if (!details.canChmod) throw LiveFilesFailure("permission_denied", "Linux denied permission changes for this folder.")
        submit(channel, "chmod", path, args = guarded(path, details).put("recursive", true)
            .put("mode", mode.toString(8).padStart(4, '0'))
            .put("fileMode", fileMode.toString(8).padStart(4, '0')))
    }

    override suspend fun paste(source: FileTarget, targetDir: FileTarget, move: Boolean, conflict: FileConflict): LivePasteResult =
        remote { channel ->
            val path = absolute(source)
            val destination = newAbsoluteChild(absolute(targetDir), path.substringAfterLast('/'), existing = true)
            val sourceAccess = inspect(channel, path)
            val args = guarded(path, sourceAccess).put("destination", destination)
                .put("destinationMountId", mountFor(destination).id).put("conflict", conflict.value)
            submit(channel, if (move) "move" else "copy", path, destination, args)
        }

    private fun submit(channel: SftpConnection, op: String, path: String, destination: String? = null, args: JSONObject): LivePasteResult {
        val supportsJobs = channel.files("jobs").optBoolean("available")
        if (!supportsJobs || receipts == null) {
            throw LiveFilesFailure("helper_required", "Enable persistent Files jobs for this SSH account before starting this operation.")
        }
        val id = receipts.create(op, path, destination, args.optString("conflict").ifBlank { null }).id
        val reply = try {
            channel.files(op, args.put("jobId", id))
        } catch (failure: LiveFilesFailure) {
            if (failure.code in setOf("invalid_response", "disconnected")) {
                throw LiveFilesFailure("unconfirmed", "Connection lost before the server confirmed acceptance. Check Transfers.")
            }
            receipts.forget(id)
            throw failure
        } catch (_: SftpFailure) {
            throw LiveFilesFailure("unconfirmed", "Connection lost before the server confirmed acceptance. Check Transfers.")
        }
        val result = reply.optJSONObject("job")?.sshJob()
        if (result == null || result.id != id || result.operation != op || result.source != path) {
            throw LiveFilesFailure("unconfirmed", "The server did not confirm job acceptance. Open Transfers to check the receipt.")
        }
        receipts.observe(result)
        if (result.state == "failed") throw LiveFilesFailure("job_failed", result.message ?: "The server could not start this job.")
        if (result.state == "skipped") return LivePasteResult(skipped = true)
        if (op != "size") invalidateListings()
        return LivePasteResult(id)
    }

    override suspend fun refreshPendingJobs(): Boolean {
        val watching = withContext(Dispatchers.IO) {
            receipts?.pending().orEmpty().filter { it.state in setOf("queued", "running", "unconfirmed") }
        }
        if (watching.isEmpty()) return false
        val ids = watching.mapTo(mutableSetOf(), LiveFileJob::id)
        return jobs().any { it.id in ids && it.state in setOf("succeeded", "skipped", "failed", "cancelled", "interrupted") }
    }

    override suspend fun jobs(): List<LiveFileJob> {
        val ordinary = ordinaryJobs()
        val outstanding = withContext(Dispatchers.IO) { receipts?.pending().orEmpty() }
        outstanding.filter { it.administrator && it.state in setOf("queued", "running", "unconfirmed") }
            .take(8).forEach { pending ->
                try {
                    adminRequest { attempt ->
                        val result = adminFileReply(transport.filesAdminStatus(pairing, pending.id, attempt, ::allowed))
                            .adminFileJob(pending)
                        if (result != null) {
                            receipts?.observe(result)
                            if (result.state !in setOf("queued", "running")) invalidateListings()
                        }
                    }
                } catch (failure: LiveFilesFailure) {
                    if (failure.code == "not_found") withContext(Dispatchers.IO) { receipts?.interrupted(pending.id) }
                    else if (failure.code in setOf("disconnected", "host_key", "key_missing", "key_rejected")) throw failure
                } catch (_: SshUpdateUnavailable) {
                    // Retain a pending receipt if the installed helper cannot report it.
                }
            }
        return ordinary + withContext(Dispatchers.IO) { receipts?.pending().orEmpty().filter { it.administrator } }
    }

    private suspend fun ordinaryJobs(): List<LiveFileJob> = remote { channel ->
        if (!supportsManagement) return@remote emptyList()
        val jobs = channel.files("jobs").sshJobs().associateByTo(linkedMapOf(), LiveFileJob::id)
        receipts?.pending()?.filter { !it.administrator && it.state in setOf("queued", "running", "unconfirmed") }?.take(48)?.forEach { pending ->
            val recent = jobs[pending.id]
            if (recent != null) {
                receipts.observe(recent)
                if (recent.state !in setOf("queued", "running") && recent.operation != "size") invalidateListings()
            } else {
                val resolved = try {
                    channel.files("job", JSONObject().put("jobId", pending.id)).optJSONObject("job")?.sshJob()
                } catch (failure: LiveFilesFailure) {
                    if (failure.code != "not_found") throw failure
                    receipts.interrupted(pending.id)
                    null
                }
                if (resolved != null) {
                    jobs[resolved.id] = resolved
                    receipts.observe(resolved)
                    if (resolved.state !in setOf("queued", "running") && resolved.operation != "size") invalidateListings()
                }
            }
        }
        jobs.values.toList() + receipts?.pending().orEmpty().filterNot { it.administrator || it.id in jobs }
    }

    fun phoneTransferChanged() = invalidateListings()

    override suspend fun upload(parent: FileTarget, name: String, input: InputStream, size: Long, progress: (Long, Long) -> Unit) {
        val caller = currentCoroutineContext()
        if (size !in 0..68_719_476_736L) throw LiveFilesFailure("size_limit", "Select a file with a known size up to 64 GiB.")
        remote { channel ->
            val path = newChild(parent, name)
            if (size == 0L && input.read() != -1) changedFile()
            channel.files("write", mountedFields(path).put("size", size)) { output ->
                var total = 0L
                val buffer = ByteArray(64 * 1024)
                try {
                    progress(total, size)
                    while (total < size) {
                        caller.ensureActive()
                        checkAccess()
                        val count = input.read(buffer, 0, minOf(buffer.size.toLong(), size - total).toInt())
                        if (count < 0 || total + count == size && input.read() != -1) changedFile()
                        output.write(buffer, 0, count)
                        total += count
                        progress(total, size)
                    }
                } finally {
                    buffer.fill(0)
                }
            }
            invalidateListings()
        }
    }

    override suspend fun saveText(target: FileTarget, expected: LiveEntry, bytes: ByteArray, originalSha256: String?) =
        remote { channel ->
            if (bytes.size > 2 * 1024 * 1024 || expected.kind != RemoteEntryKind.File ||
                originalSha256?.matches(Regex("[a-f0-9]{64}")) != true) changedFile()
            val path = absolute(target)
            channel.files("write", mountedFields(path).put("sha256", originalSha256).put("size", bytes.size)) { it.write(bytes) }
            invalidateListings()
        }

    private fun change(channel: SftpConnection, operation: String, path: String) {
        channel.files(operation, mountedFields(path))
        invalidateListings()
    }

    private fun inspect(channel: SftpConnection, path: String): LiveFileAccess {
        val mount = mountFor(path)
        val details = channel.files("inspect", JSONObject().put("path", path).put("mountId", mount.id)).sshAccess()
        if (details.mountId != mount.id) {
            throw LiveFilesFailure("unmounted", "The selected filesystem changed. Refresh the storage locations.")
        }
        return details
    }

    private fun guarded(path: String, details: LiveFileAccess): JSONObject {
        val identity = details.identity ?: throw LiveFilesFailure("file_changed", "The server could not verify the selected item.")
        return mountedFields(path).put("identity", identity)
    }

    private fun mountedFields(path: String): JSONObject {
        checkAccess()
        return JSONObject().put("path", path).put("mountId", mountFor(path).id)
    }

    private fun mountFor(path: String): SshMount {
        if (!supportsManagement) throw LiveFilesFailure("helper_required", "Enable the Nexora Files helper for file changes.")
        val expected = knownMountPaths.filter { SftpPathPolicy.beneath(path, it) }.maxByOrNull(String::length)
        return expected?.let(liveMounts::get) ?: throw LiveFilesFailure("unmounted", "The selected filesystem is unavailable.")
    }

    private fun homePath(path: String) = connectedHome?.let { SftpPathPolicy.beneath(path, it) } == true

    private fun location(target: FileTarget): LiveLocation {
        val saved = catalog?.locations?.firstOrNull { it.id == target.locationId }
        if (saved == null || (!saved.system && !supportsManagement && storage().mountedLocations().none {
                it.id == saved.id && it.mountPath == saved.mountPath
            })) throw LiveFilesFailure("unmounted", "This storage location is unavailable or unmounted.")
        return saved
    }

    private fun absolute(target: FileTarget): String = SftpPathPolicy.resolve(location(target).mountPath, target.path)

    private fun newChild(parent: FileTarget, name: String) = newAbsoluteChild(absolute(parent), name)

    private fun newAbsoluteChild(parent: String, name: String, existing: Boolean = false): String {
        if (!(if (existing) visibleSftpName(name) else validLiveFileName(name))) {
            throw LiveFilesFailure("invalid_name", "Enter a valid file or folder name.")
        }
        return SftpPathPolicy.resolve(parent, name)
    }

    private fun parentPath(path: String) = path.substringBeforeLast('/').ifEmpty { "/" }

    private fun invalidateListings() {
        synchronized(directories) { directories.clear() }
    }

    private fun checkedPath(channel: SftpConnection, location: LiveLocation, target: FileTarget, linkMetadata: Boolean = false): String {
        val path = SftpPathPolicy.resolve(location.mountPath, target.path)
        if (supportsManagement) mountFor(path)
        val attrs = channel.lstat(path)
        val checked = if (linkMetadata && attrs.kind == SftpKind.Link) parentPath(path) else path
        if (channel.realpath(checked) != checked || (attrs.kind == SftpKind.Link && !linkMetadata)) {
            throw LiveFilesFailure("protected", "Nexora does not follow symbolic links.")
        }
        if (!supportsManagement && !location.system) {
            val mount = filesystem(channel, location.mountPath)
            val root = filesystem(channel, "/")
            if (mount != null && root != null && mount.id != 0L && mount.id == root.id) {
                throw LiveFilesFailure("unmounted", "The data mount could not be verified.")
            }
        }
        return path
    }

    private fun filesystem(channel: SftpConnection, path: String): SftpFilesystem? =
        try {
            channel.statVfs(path)
        } catch (failure: SftpFailure) {
            if (failure.kind == SftpFailure.Kind.CONNECTION) throw failure
            null
        }

    private fun isWritableHome(directory: SftpAttributes, filesystem: SftpFilesystem?): Boolean {
        val expected = homeFilesystem ?: return false
        val fs = filesystem ?: return false
        val mode = directory.permissions ?: return false
        return fs.id == expected && !fs.readOnly && mode and 0b100100100 != 0 && mode and 0b010010010 != 0
    }

    private suspend fun <T> remote(operation: (SftpConnection) -> T): T = lock.withLock {
        try {
            withContext(Dispatchers.IO) {
                checkAccess()
                val current = connected()
                val result = operation(current)
                coroutineContext.ensureActive()
                checkAccess()
                result
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: SshFailure) {
            throw translateSsh(failure)
        } catch (failure: SftpFailure) {
            throw translateSftp(failure)
        }
    }

    private fun connected(): SftpConnection {
        synchronized(connectionLock) { connection?.takeIf { it.isConnected } }?.let { return it }
        val next = SshConnectAttempt()
        synchronized(connectionLock) {
            checkAccess()
            attempt?.close()
            attempt = next
        }
        val opened = transport.openSftp(pairing, requireNotNull(pairing.ssh), attempt = next)
        try {
            val home = try {
                opened.realpath(opened.home()).takeIf {
                    it != "/" && SftpPathPolicy.allowed(it) && opened.lstat(it).kind == SftpKind.Directory
                }
            } catch (failure: SftpFailure) {
                if (failure.kind !in setOf(SftpFailure.Kind.DENIED, SftpFailure.Kind.MISSING)) throw failure
                null
            }
            val filesystem = home?.let { runCatching { opened.statVfs(it) }.getOrNull() }
            synchronized(connectionLock) {
                checkAccess()
                if (connectedHome != home) {
                    catalog = null
                    synchronized(directories) { directories.clear() }
                }
                connection = opened
                connectedHome = home
                homeFilesystem = filesystem?.id?.takeIf { it != 0L && !filesystem.readOnly }
            }
            return opened
        } catch (failure: Exception) {
            opened.close()
            throw failure
        }
    }

    private fun allowed() = !closed && !paused && access()

    private fun checkAccess() {
        if (!allowed()) throw LiveFilesFailure("disconnected", "Verify your Nexora session and unlock Files again.")
    }

    fun pause() {
        synchronized(connectionLock) {
            paused = true
            adminAttempt?.close()
            adminAttempt = null
            attempt?.close()
            attempt = null
            connection = null
        }
    }

    fun resume() { paused = false }

    override fun close() {
        synchronized(connectionLock) {
            closed = true
            adminAttempt?.close()
            adminAttempt = null
            // Closing the socket immediately interrupts any library call on the IO thread.
            attempt?.close()
            attempt = null
            connection = null
            catalog = null
        }
        synchronized(directories) { directories.clear() }
        transfers.value = emptyList()
        phoneTransfers?.close()
    }

    private companion object {
        const val ROOT = "sftp-root"
        const val HOME = "sftp-home"
        val quickNames = setOf("Documents", "Downloads", "Pictures", "Music", "Videos")
    }
}

private fun child(parent: String, name: String) = if (parent.isEmpty()) name else "$parent/$name"
private fun absoluteChild(parent: String, name: String) = "${parent.trimEnd('/')}/$name"
private fun changedFile(): Nothing =
    throw LiveFilesFailure("file_changed", "The server file changed. Refresh its folder and try again.")

private fun protectedAdmin(): LiveFilesFailure =
    LiveFilesFailure("protected", "Administrator Files changes are unavailable for this location or item.")

private fun unconfirmedAdmin(): LiveFilesFailure =
    LiveFilesFailure("unconfirmed", "The server did not confirm acceptance. Check the original request in Transfers.")

private fun translateSsh(failure: SshFailure): LiveFilesFailure = when (failure.kind) {
    SshFailure.Kind.NO_VPN -> LiveFilesFailure("disconnected", "Reconnect this phone to NetBird.")
    SshFailure.Kind.HOST_KEY -> LiveFilesFailure("host_key", "SSH host key changed. Verify it in SSH connection settings.")
    SshFailure.Kind.KEY_MISSING -> LiveFilesFailure("key_missing", "Generate a device key in SSH key setup.")
    SshFailure.Kind.AUTHENTICATION -> LiveFilesFailure("key_rejected", "Authorize this phone with sudo nexora-setup ssh-add-key.")
    SshFailure.Kind.CONNECTION -> LiveFilesFailure("disconnected", "The SSH server is unavailable.")
}

private fun translateSftp(failure: SftpFailure): LiveFilesFailure = when (failure.kind) {
    SftpFailure.Kind.SUBSYSTEM -> LiveFilesFailure("sftp_unavailable", "OpenSSH did not accept the SFTP subsystem.")
    SftpFailure.Kind.MISSING -> LiveFilesFailure("not_found", "This item no longer exists.")
    SftpFailure.Kind.DENIED -> LiveFilesFailure("permission_denied", "Permission denied.")
    SftpFailure.Kind.CONNECTION -> LiveFilesFailure("disconnected", "The SFTP connection was lost.")
    SftpFailure.Kind.UNSUPPORTED -> LiveFilesFailure("unsupported", "The SSH server does not support this operation.")
    SftpFailure.Kind.INVALID_PATH -> LiveFilesFailure("invalid_path", "This folder path is unavailable.")
    SftpFailure.Kind.EXISTS -> LiveFilesFailure("exists", "An item with that name already exists.")
    SftpFailure.Kind.READ_ONLY -> LiveFilesFailure("read_only", "This filesystem is read-only.")
    SftpFailure.Kind.TOO_MANY -> LiveFilesFailure("too_many", "This directory has too many entries to display.")
    SftpFailure.Kind.FAILED -> LiveFilesFailure("sftp_error", "OpenSSH could not complete the request. Check Linux permissions and mount status.")
}

internal fun sortLiveEntries(entries: List<LiveEntry>, order: FileOrder, descending: Boolean): List<LiveEntry> {
    val name = compareBy<LiveEntry> { it.name.lowercase(Locale.ROOT) }.thenBy { it.name }
    val comparator = when (order) {
        FileOrder.Name -> name
        FileOrder.Size -> compareBy<LiveEntry> { it.sizeBytes }.then(name)
        FileOrder.Modified -> compareBy<LiveEntry> { it.modifiedMs }.then(name)
        FileOrder.Type -> compareBy<LiveEntry> { it.kind }.thenBy { it.name.substringAfterLast('.', "").lowercase(Locale.ROOT) }.then(name)
    }
    return entries.sortedWith(compareByDescending<LiveEntry> { it.directory }.then(if (descending) comparator.reversed() else comparator))
}

private fun LivePage.filtered(order: FileOrder, descending: Boolean, hidden: Boolean): LivePage =
    copy(entries = sortLiveEntries(entries.filter { hidden || !it.name.startsWith('.') }, order, descending))
private fun SftpAttributes.asEntry(name: String, path: String): LiveEntry {
    val type = when (kind) {
        SftpKind.Directory -> RemoteEntryKind.Directory
        SftpKind.File -> RemoteEntryKind.File
        SftpKind.Link -> RemoteEntryKind.Link
        SftpKind.Other -> RemoteEntryKind.Other
    }
    return LiveEntry(name, path, kind == SftpKind.Directory, size ?: 0L,
        (modifiedSeconds ?: 0L) * 1_000, permissions?.and(4095)?.toString(8).orEmpty(), type,
        ownerUid = uid, groupGid = gid, sizeKnown = size != null)
}

internal fun StorageUiState.mountedLocations(): List<LiveLocation> {
    if (error != null || at == null) return emptyList()
    val roots = listOf("/Storage", "/media", "/run/media", "/mnt", "/srv", "/data")
    return devices.flatMap { device ->
        device.filesystems.flatMap { volume ->
            volume.mounts.filter { path -> roots.any { SftpPathPolicy.beneath(path, it) } && SftpPathPolicy.allowed(path) }
                .map { path ->
                    val id = java.util.UUID.nameUUIDFromBytes("${device.id}|$path".toByteArray(Charsets.UTF_8))
                    LiveLocation(id.toString(), volume.label.ifBlank { path.substringAfterLast('/') }, path,
                        volume.type, volume.usedBytes, volume.totalBytes, device.raid?.level,
                        readOnly = true, system = false)
                }
        }
    }.distinctBy { it.mountPath }.sortedBy { it.name.lowercase(Locale.ROOT) }
}


private fun isStorageShortcut(mount: SshMount, home: String?): Boolean {
    if (mount.protected || mount.path == "/" || mount.path == "/tmp") return false
    if (home != null && SftpPathPolicy.beneath(home, mount.path)) return false
    if (mount.filesystem in setOf("overlay", "tmpfs", "ramfs", "proc", "sysfs", "devtmpfs", "devpts", "cgroup", "cgroup2", "autofs")) return false
    val runtime = listOf("/proc", "/sys", "/dev", "/run", "/var/lib/containers", "/var/lib/docker")
    return runtime.none { SftpPathPolicy.beneath(mount.path, it) } ||
        SftpPathPolicy.beneath(mount.path, "/run/media")
}
