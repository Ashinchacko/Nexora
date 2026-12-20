package io.nexora.mock.files.live

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import io.nexora.mock.auth.Pairing
import io.nexora.mock.ssh.*
import java.io.Closeable
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Created only by the device-unlocked Files model. A service or reboot cannot grant access. */
internal class PhoneTransferQueue(
    private val application: Application,
    private val pairing: Pairing,
    private val access: () -> Boolean,
    private val onUpload: () -> Unit = {},
) : Closeable {
    private val ledger = TransferLedger(application.noBackupFilesDir, pairing)
    private val resolver = application.contentResolver
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val commands = Channel<() -> Unit>(Channel.UNLIMITED)
    private val status = MutableStateFlow<List<LiveFileJob>>(emptyList())
    val jobs = status.asStateFlow()
    private val records = MutableStateFlow<List<PhoneTransfer>>(emptyList())
    val items = records.asStateFlow()
    private val problem = MutableStateFlow<String?>(null)
    val issue = problem.asStateFlow()
    val active: Boolean get() = !closed && records.value.any { it.pending }
    @Volatile private var closed = false
    @Volatile private var attempt: SshConnectAttempt? = null
    private val lock = Any()
    private var currentId: String? = null
    private var foreground = false
    private var accepting = true

    init {
        scope.launch {
            // Wait for any old binding's socket and blocking provider writes to unwind before opening the ledger.
            binding.withLock {
                try {
                    coroutineScope {
                        val initial = ledger.load()
                        initial.filter { it.terminal }.forEach { ledger.part(it).delete() }
                        publish(initial.map { it.recovered(System.currentTimeMillis()) })
                        launch { drive() }
                        for (command in commands) command()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    accepting = false
                    problem.value = "Cannot read or save the transfer queue safely. Check Android storage and reopen Files."
                } finally {
                    if (foreground) PhoneTransferService.stop(application, this@PhoneTransferQueue)
                }
            }
        }
    }

    fun uploads(parent: TransferEndpoint, uris: List<Uri>) = submit {
        uris.distinct().map { uri ->
            val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
            val (name, bytes) = resolver.query(uri, columns, null, null, null)?.use { row ->
                if (row.moveToFirst() && !row.isNull(0) && !row.isNull(1)) row.getString(0) to row.getLong(1) else null
            } ?: throw LiveFilesFailure("unknown_size", "Select a document with a known name and size.")
            if (!validLiveFileName(name) || bytes !in 0..MAX_TRANSFER_SIZE) throw LiveFilesFailure(
                "size_limit", "Choose a valid file name and a file of at most 64 GiB.")
            val endpoint = parent.copy(path = SftpPathPolicy.resolve(parent.path, name), identity = null)
            PhoneTransfer(upload = true, name = name, size = bytes, uri = uri.toString(), remote = endpoint)
        }
    }

    fun folderUploads(
        parents: Map<List<String>, TransferEndpoint>, tree: Uri, entries: List<FolderUploadFile>,
    ) = submit {
        entries.map { file ->
            val parent = parents.getValue(file.parts.dropLast(1))
            val path = SftpPathPolicy.resolve(parent.path, file.parts.last())
            PhoneTransfer(upload = true, name = file.parts.last(), size = file.bytes,
                uri = file.uri.toString(), sourceTree = tree.toString(), parentKey = folderInodeKey(parent.identity),
                remote = parent.copy(path = path, identity = null))
        }
    }

    fun downloads(files: List<Pair<TransferEndpoint, LiveEntry>>, uri: Uri, tree: Boolean) = submit {
        files.map { (remote, entry) ->
            if (remote.identity.isNullOrBlank() || entry.kind !in setOf(RemoteEntryKind.Directory, RemoteEntryKind.File) ||
                !entry.directory && (!entry.sizeKnown || entry.sizeBytes !in 0..MAX_TRANSFER_SIZE)) {
                throw LiveFilesFailure("invalid_file", "Select a folder or a regular file of at most 64 GiB.")
            }
            PhoneTransfer(upload = false, archive = entry.directory, size = if (entry.directory) 0 else entry.sizeBytes,
                name = if (entry.directory) entry.name + ".zip" else entry.name, uri = uri.toString(), tree = tree, remote = remote)
        }
    }

    private fun submit(build: () -> List<PhoneTransfer>) = command {
        val additions = build()
        require(additions.size in 1..50)
        synchronized(lock) {
            val remaining = records.value.filterNot { it.terminal }
            if (remaining.size + additions.size > TransferLedger.MAX_ITEMS) {
                throw LiveFilesFailure("full", "Finish or cancel pending transfers before adding more.")
            }
            val history = records.value.filter { it.terminal }.takeLast(
                minOf(32, TransferLedger.MAX_ITEMS - remaining.size - additions.size))
            try {
                additions.distinctBy { it.grantUri }.forEach { item ->
                    val uri = Uri.parse(item.grantUri)
                    require(uri.scheme == "content" && item.grantUri.length < 8192 && item.uri.length < 8192)
                    resolver.takePersistableUriPermission(uri, item.grant())
                }
                persist(history + remaining + additions)
            } catch (failure: Exception) {
                additions.forEach(::releaseIfUnused)
                throw failure
            }
        }
    }

    private fun PhoneTransfer.grant() = Intent.FLAG_GRANT_READ_URI_PERMISSION or
        (if (upload) 0 else Intent.FLAG_GRANT_WRITE_URI_PERMISSION)

    private fun releaseIfUnused(item: PhoneTransfer) {
        if (records.value.none { it.grantUri == item.grantUri && !it.terminal } && !ledger.usedElsewhere(item.grantUri)) {
            runCatching { resolver.releasePersistableUriPermission(Uri.parse(item.grantUri), item.grant()) }
        }
    }

    private fun command(block: () -> Unit) {
        if (!accepting || closed) return
        commands.trySend {
            try {
                problem.value = null
                if (!closed) block()
                wake.trySend(Unit)
            } catch (error: Exception) {
                problem.value = when (error) {
                    is LiveFilesFailure -> error.message
                    is SecurityException -> "Android could not keep access to this document. Select a provider that allows persistent access."
                    else -> "Could not save this transfer. Check Android storage and document permissions."
                }
            }
        }
    }

    fun change(id: String, action: TransferAction) = command {
        synchronized(lock) {
            val item = records.value.firstOrNull { it.id == id } ?: return@synchronized
            if (action !in item.actions) return@synchronized
            replace(item, item.change(action))
            if (currentId == id) attempt?.close()
        }
    }

    fun timeout() = command {
        synchronized(lock) {
            persist(records.value.map {
                if (it.pending) it.copy(state = "paused", error = "Android’s background transfer time limit was reached.") else it
            })
            attempt?.close()
        }
    }

    private fun persist(updated: List<PhoneTransfer>) {
        ledger.save(updated)
        publish(updated)
    }

    private fun publish(updated: List<PhoneTransfer>) {
        records.value = updated
        status.value = updated.asReversed().map(PhoneTransfer::job)
        if (active != foreground) {
            foreground = active
            if (foreground) PhoneTransferService.start(application, this)
            else PhoneTransferService.stop(application, this)
        }
    }

    private fun replace(old: PhoneTransfer, next: PhoneTransfer): PhoneTransfer {
        val value = next.copy(updated = System.currentTimeMillis())
        persist(records.value.map { if (it === old) value else it })
        val title = when {
            old.state == value.state -> null
            value.state == "succeeded" -> if (value.upload) "Upload completed" else "Download completed"
            value.state == "waiting" && value.failures == 1 && value.error?.startsWith("Connection interrupted") == true ->
                "Transfer waiting for connection"
            value.state in setOf("failed", "blocked") -> "Transfer needs attention"
            else -> null
        }
        if (title != null) {
            PhoneTransferService.report(application, value.id, title, "Open Files → Transfers for details.",
                if (value.state == "waiting") "waiting" else "result")
        }
        return records.value.first { it.id == value.id }
    }

    private suspend fun drive() {
        while (currentCoroutineContext().isActive) {
            val now = System.currentTimeMillis()
            val pending = records.value.filter { it.pending }
            val ready = pending.firstOrNull { it.nextTry <= now }
            if (ready == null || !access()) {
                val delay = if (ready != null) 2_000L else pending.minOfOrNull { it.nextTry - now }
                if (delay == null) wake.receive()
                else withTimeoutOrNull(delay.coerceIn(100L, 30_000L)) { wake.receive() }
                continue
            }
            run(ready)
        }
    }

    private fun run(selected: PhoneTransfer) {
        val connection = SshConnectAttempt()
        var current = synchronized(lock) {
            if (closed || records.value.none { it === selected }) return
            currentId = selected.id
            attempt = connection
            replace(selected, selected.copy(state = "running", error = null, nextTry = 0))
        }
        fun guard() {
            if (closed || !access() || records.value.none { it === current }) {
                throw LiveFilesFailure("disconnected", "Waiting for verified access.")
            }
        }
        try {
            guard()
            val result = SshTransport(application).openSftp(pairing, requireNotNull(pairing.ssh), attempt = connection).use { ssh ->
                guard()
                PhoneTransferRun(resolver, ledger, ssh, ::guard) { next ->
                    synchronized(lock) {
                        guard()
                        current = replace(current, next)
                    }
                }.execute(current)
            }
            synchronized(lock) {
                guard()
                current = replace(current, result)
                if (result.terminal) {
                    ledger.part(result).delete()
                    releaseIfUnused(result)
                    if (result.upload && result.state == "succeeded") onUpload()
                }
            }
        } catch (failure: Exception) {
            synchronized(lock) {
                if (closed || records.value.none { it === current } || current.terminal) return
                val next = current.afterFailure(failure, System.currentTimeMillis())
                if (next.state == "blocked") {
                    // One rejected key is sufficient. Do not probe it again for every queued document.
                    persist(records.value.map {
                        if (it.pending) it.copy(state = "blocked", error = next.error, updated = next.updated) else it
                    })
                } else replace(current, next)
            }
        } finally {
            connection.close()
            synchronized(lock) { attempt = null; currentId = null }
        }
    }

    override fun close() {
        closed = true
        attempt?.close()
        scope.cancel()
    }

    private companion object {
        val binding = Mutex()
    }
}

internal fun PhoneTransfer.recovered(now: Long) = when {
    state == "running" -> copy(state = "queued", nextTry = 0)
    state == "waiting" -> copy(nextTry = nextTry.coerceAtMost(now + 30_000))
    else -> this
}

internal fun PhoneTransfer.afterFailure(failure: Exception, now: Long): PhoneTransfer {
    val ssh = (failure as? SshFailure)?.kind
    val sftp = (failure as? SftpFailure)?.kind
    val code = (failure as? LiveFilesFailure)?.code
    if (ssh in setOf(SshFailure.Kind.HOST_KEY, SshFailure.Kind.KEY_MISSING, SshFailure.Kind.AUTHENTICATION)) {
        val message = if (ssh == SshFailure.Kind.HOST_KEY) "SSH host key changed. Verify the server in SSH settings."
            else "Check the authorized device key in SSH settings, then retry."
        return copy(state = "blocked", error = message, updated = now)
    }
    if (ssh == SshFailure.Kind.NO_VPN || ssh == SshFailure.Kind.CONNECTION ||
        sftp == SftpFailure.Kind.CONNECTION || code == "disconnected" || code == "busy") {
        val delay = minOf(30_000L, 2_000L shl failures.coerceIn(0, 4))
        val message = if (code == "busy") "Server is busy. Retrying automatically."
            else "Connection interrupted. Waiting to reconnect."
        return copy(state = "waiting", error = message, failures = (failures + 1).coerceAtMost(5),
            nextTry = now + delay, updated = now)
    }
    val message = when {
        code == "invalid_path" || sftp == SftpFailure.Kind.UNSUPPORTED ->
            "Check the selected path and install the current Nexora Files helper."
        publishing -> "Check the Android document before trying again. A partial or changed output will not be overwritten."
        failure is LiveFilesFailure -> failure.message
        failure is SecurityException -> "Android document access was revoked. Cancel and select the document again."
        sftp != null -> "The server file is unavailable. Check access and refresh the folder."
        failure is IOException -> "Check the selected Android document and available storage."
        else -> "The transfer could not be verified. Check the server helper and the selected file."
    }
    return copy(state = "failed", error = message, updated = now)
}
