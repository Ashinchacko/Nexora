package io.nexora.mock.files.live

import io.nexora.mock.StorageUiState
import io.nexora.mock.auth.Pairing
import io.nexora.mock.ssh.*
import java.io.Closeable
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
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
    private val lock = Mutex()
    private val connectionLock = Any()
    @Volatile private var closed = false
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
        val root = LiveLocation(ROOT, "Root filesystem", "/", "", null, null, null, true, true)
        val home = connectedHome
        val personal = home?.let {
            LiveLocation(HOME, "Home", it, "", null, null, null, homeFilesystem == null, true, isHome = true)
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
            val writable = location.isHome && isWritableHome(channel, path)
            val page = LivePage(directory.asEntry(path.substringAfterLast('/').ifEmpty { location.name }, target.path), entries,
                nextCursor = null, writable = writable, canRename = false)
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
        channel.lstat(path).asEntry(path.substringAfterLast('/').ifEmpty { location.name }, target.path)
    }

    override suspend fun mkdir(parent: FileTarget, name: String): LiveEntry = remote { channel ->
        if (!validLiveFileName(name)) throw LiveFilesFailure("invalid_name", "Enter a valid folder name.")
        val location = location(parent)
        val path = checkedPath(channel, location, parent)
        if (!location.isHome || !isWritableHome(channel, path)) {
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

    private fun isWritableHome(channel: SftpConnection, path: String): Boolean {
        val expected = homeFilesystem ?: return false
        val fs = runCatching { channel.statVfs(path) }.getOrNull() ?: return false
        val mode = channel.lstat(path).permissions ?: return false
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
        if (closed || !access()) throw LiveFilesFailure("disconnected", "Verify your Nexora session and unlock Files again.")
    }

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

private fun LivePage.filtered(order: FileOrder, descending: Boolean, hidden: Boolean): LivePage {
    val name = compareBy<LiveEntry> { it.name.lowercase(Locale.ROOT) }.thenBy { it.name }
    val comparator = when (order) {
        FileOrder.Name -> name
        FileOrder.Size -> compareBy<LiveEntry> { it.sizeBytes }.then(name)
        FileOrder.Modified -> compareBy<LiveEntry> { it.modifiedMs }.then(name)
    }
    return copy(entries = entries.filter { hidden || !it.name.startsWith('.') }
        .sortedWith(compareByDescending<LiveEntry> { it.directory }.then(if (descending) comparator.reversed() else comparator)))
}

private fun SftpAttributes.asEntry(name: String, path: String): LiveEntry {
    val type = when (kind) {
        SftpKind.Directory -> RemoteEntryKind.Directory
        SftpKind.File -> RemoteEntryKind.File
        SftpKind.Link -> RemoteEntryKind.Link
        SftpKind.Other -> RemoteEntryKind.Other
    }
    return LiveEntry(name, path, kind == SftpKind.Directory, size ?: 0L,
        (modifiedSeconds ?: 0L) * 1_000, permissions?.and(511)?.toString(8).orEmpty(), type)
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
