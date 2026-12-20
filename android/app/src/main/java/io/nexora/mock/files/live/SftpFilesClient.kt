package io.nexora.mock.files.live

import io.nexora.mock.StorageUiState
import io.nexora.mock.auth.Pairing
import io.nexora.mock.ssh.*
import java.io.Closeable
import java.io.OutputStream
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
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
) : FilesDataSource, Closeable {
    override val supportsContent = true
    private val lock = Mutex()
    private val connectionLock = Any()
    @Volatile private var closed = false
    @Volatile private var paused = false
    private var attempt: SshConnectAttempt? = null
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
        val root = LiveLocation(ROOT, "Root filesystem", "/", "", null, null, null, true, true,
            filesystemReadOnly = filesystem(channel, "/")?.readOnly)
        val home = connectedHome
        val personal = home?.let {
            LiveLocation(HOME, "Home", it, "", null, null, null, homeFilesystem == null, true, isHome = true,
                filesystemReadOnly = filesystem(channel, it)?.readOnly)
        }
        val volumes = storage().mountedLocations()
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
                if (!validLiveFileName(entry.name)) return@mapNotNull null
                val relative = child(target.path, entry.name)
                val absolute = absoluteChild(path, entry.name)
                if (!SftpPathPolicy.allowed(absolute) && absolute !in setOf("/dev", "/proc", "/sys")) return@mapNotNull null
                entry.attributes.asEntry(entry.name, relative).let {
                    if (SftpPathPolicy.allowed(absolute)) it else it.copy(directory = false, kind = RemoteEntryKind.Other)
                }
            }
            val fs = filesystem(channel, path)
            val writable = location.isHome && isWritableHome(directory, fs)
            val page = LivePage(directory.asEntry(path.substringAfterLast('/').ifEmpty { location.name }, target.path), entries,
                nextCursor = null, writable = writable, canRename = false, filesystemReadOnly = fs?.readOnly)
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
            // Content reads are scoped to the home and identified data mounts.
            if (location.system && !location.isHome) {
                throw LiveFilesFailure("read_only", "File contents are available from Home and mounted storage.")
            }
            val path = checkedPath(channel, location, target)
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

    override suspend fun scan(target: FileTarget, query: String?, hidden: Boolean): LiveScan {
        val caller = currentCoroutineContext()
        return remote { channel ->
            val location = location(target)
            if (location.system && !location.isHome) {
                throw LiveFilesFailure("read_only", "Subfolder scans are available from Home and mounted storage.")
            }
            val initial = checkedPath(channel, location, target)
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
                if (filesystem(channel, path)?.id != device) {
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
                    if (!validLiveFileName(entry.name) || !SftpPathPolicy.allowed(absoluteChild(path, entry.name))) {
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

    override suspend fun mkdir(parent: FileTarget, name: String): LiveEntry = remote { channel ->
        if (!validLiveFileName(name)) throw LiveFilesFailure("invalid_name", "Enter a valid folder name.")
        val location = location(parent)
        val path = checkedPath(channel, location, parent)
        if (!location.isHome || !isWritableHome(channel.lstat(path), filesystem(channel, path))) {
            throw LiveFilesFailure("read_only", "This location is read-only in Nexora.")
        }
        val relative = child(parent.path, name)
        val destination = SftpPathPolicy.resolve(location.mountPath, relative)
        checkAccess()
        channel.mkdir(destination)
        synchronized(directories) { directories.remove(parent) }
        channel.lstat(destination).asEntry(name, relative)
    }

    // OpenSSH's v3 directory rename can race its existence check. JSch normally
    // requests the POSIX extension, which may overwrite the destination.
    override suspend fun rename(target: FileTarget, name: String): LiveEntry =
        throw LiveFilesFailure("read_only", "Safe no-overwrite rename is unavailable over this SFTP connection.")

    private fun location(target: FileTarget): LiveLocation {
        val saved = catalog?.locations?.firstOrNull { it.id == target.locationId }
        if (saved == null || (!saved.system && storage().mountedLocations().none {
                it.id == saved.id && it.mountPath == saved.mountPath
            })) {
            throw LiveFilesFailure("unmounted", "This storage location is unavailable or unmounted.")
        }
        return saved
    }

    private fun checkedPath(channel: SftpConnection, location: LiveLocation, target: FileTarget, linkMetadata: Boolean = false): String {
        val path = SftpPathPolicy.resolve(location.mountPath, target.path)
        val attrs = channel.lstat(path)
        val checked = if (linkMetadata && attrs.kind == SftpKind.Link) path.substringBeforeLast('/').ifEmpty { "/" } else path
        if (channel.realpath(checked) != checked || (attrs.kind == SftpKind.Link && !linkMetadata)) {
            throw LiveFilesFailure("permission_denied", "Nexora does not follow symbolic links.")
        }
        if (!location.system && runCatching {
                val mount = channel.statVfs(location.mountPath).id
                mount != 0L && mount == channel.statVfs("/").id
            }.getOrDefault(false)) {
            throw LiveFilesFailure("unmounted", "The data mount could not be verified.")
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
            throw when (failure.kind) {
                SshFailure.Kind.NO_VPN -> LiveFilesFailure("disconnected", "Reconnect this phone to NetBird.")
                SshFailure.Kind.HOST_KEY -> LiveFilesFailure("host_key", "SSH host key changed. Verify it in SSH connection settings.")
                SshFailure.Kind.KEY_MISSING -> LiveFilesFailure("key_missing", "Generate a device key in SSH key setup.")
                SshFailure.Kind.AUTHENTICATION -> LiveFilesFailure("key_rejected", "Authorize this phone with sudo nexora-setup ssh-add-key.")
                SshFailure.Kind.CONNECTION -> LiveFilesFailure("disconnected", "The SSH server is unavailable.")
            }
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

    private fun checkAccess() {
        if (closed || paused || !access()) throw LiveFilesFailure("disconnected", "Verify your Nexora session and unlock Files again.")
    }

    fun pause() {
        synchronized(connectionLock) {
            paused = true
            attempt?.close()
            attempt = null
            connection = null
        }
    }

    fun resume() { paused = false }

    override fun close() {
        synchronized(connectionLock) {
            closed = true
            // Closing the socket immediately interrupts any library call on the IO thread.
            attempt?.close()
            attempt = null
            connection = null
            catalog = null
        }
        synchronized(directories) { directories.clear() }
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
