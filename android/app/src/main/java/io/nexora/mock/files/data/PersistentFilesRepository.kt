package io.nexora.mock.files.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Thread-safe, atomic virtual mutations. State is published only after a successful private-store write. */
class PersistentFilesRepository(private val profileId: String, private val store: FilesStore,
    private val volumeSource: (() -> List<FileVolume>)? = null, private val gate: Any = Any()) : FilesRepository {
    private var backing = runCatching { FilesCodec.decode(store.load(profileId)) }.getOrNull() ?: filesSeed()
    private var policy = VolumeAccess(volumeSource?.invoke().orEmpty(), volumeSource != null)
    private val mutable = MutableStateFlow(policy.visible(backing))
    init { refreshVolumes() }
    /** Called synchronously by the profile owner before returning a topology-changing storage command. */
    fun refreshVolumes() = synchronized(gate) {
        policy = VolumeAccess(volumeSource?.invoke().orEmpty(), volumeSource != null)
        val next = policy.prepare(backing)
        if (next != backing) runCatching { save(next) }
        mutable.value = policy.visible(backing)
    }
    private fun save(next: FilesState) {
        FilesCodec.validate(next); val encoded = FilesCodec.encode(next)
        require(encoded.length <= MAX_SERIALIZED) { "Demo storage limit reached" }
        store.save(profileId, encoded); backing = next
    }
    override val state: StateFlow<FilesState> = mutable.asStateFlow()
    companion object { const val MAX_ENTRIES = 1000; const val MAX_TEXT = 32768; const val MAX_TRANSFERS = 60; const val MAX_SERIALIZED = 1_500_000 }
    private fun file(s: FilesState, path: String): VirtualFile { policy.access(s, path); return s.entry(path) ?: error("Virtual item not found") }
    private fun folder(s: FilesState, path: String): VirtualFile = file(s, path).also { require(it.directory) { "Destination must be a folder" } }
    private fun text(value: String) { require(value.length <= MAX_TEXT && '\u0000' !in value) { "Text exceeds 32 KiB or contains NUL" } }
    private fun selected(s: FilesState, paths: List<String>, download: Boolean = false): List<String> {
        require(paths.isNotEmpty()) { "Select an item" }
        val canonical = paths.map { VirtualPaths.canonical(it) }.distinct()
        canonical.forEach { require(it != "/") { "Virtual root is protected" }; if (download) require(policy.downloadAllowed(s, it)) { "Cannot transfer this mount location" } else policy.mutablePath(s, it); file(s, it) }
        return canonical.filter { p -> canonical.none { it != p && VirtualPaths.contains(it, p) } }
    }
    private fun mutate(message: String, change: (FilesState) -> FilesState): FileResult = synchronized(gate) { try {
        refreshVolumes()
        val next = change(policy.prepare(backing))
        save(next); mutable.value = policy.visible(next)
        FileResult(true, message)
    } catch (e: Exception) { FileResult(false, e.message ?: "Virtual operation failed") } }
    override fun createFolder(parent: String, name: String) = create(parent, name, true, "")
    override fun createFile(parent: String, name: String, text: String) = create(parent, name, false, text)
    private fun create(parent: String, name: String, directory: Boolean, content: String) = mutate("Created in virtual filesystem") { s ->
        folder(s, parent); text(content)
        val path = VirtualPaths.child(parent, name); policy.mutablePath(s, path)
        require(s.entry(path) == null) { "An item with this name already exists" }
        val kind = if (directory) FileKind.Folder else inferredKind(name)
        val editable = kind in setOf(FileKind.Text, FileKind.Config, FileKind.Script, FileKind.Log)
        require(content.isEmpty() || editable) { "Binary sample files do not accept text" }
        s.copy(entries = s.entries + VirtualFile(path, directory, kind, content.toByteArray(Charsets.UTF_8).size.toLong(), s.now, text = if (editable) content else null))
    }
    override fun rename(path: String, name: String) = mutate("Renamed virtual item") { s -> relocate(s, listOf(path), VirtualPaths.parent(path), false, name) }
    override fun copy(paths: List<String>, destination: String) = mutate("Copied virtual items") { relocate(it, paths, destination, true) }
    override fun move(paths: List<String>, destination: String) = mutate("Moved virtual items") { relocate(it, paths, destination, false) }
    private fun relocate(s: FilesState, paths: List<String>, destination: String, copy: Boolean, newName: String? = null): FilesState {
        val roots = selected(s, paths); val dest = folder(s, destination).path
        val replacements = roots.associateWith { VirtualPaths.child(dest, newName ?: file(s, it).name).also { target -> policy.mutablePath(s, target) } }
        roots.forEach { root -> require(!VirtualPaths.contains(root, dest)) { "Cannot place an item inside itself" } }
        val affected = s.entries.filter { f -> roots.any { VirtualPaths.contains(it, f.path) } }
        val transformed = affected.map { f -> val root = roots.first { VirtualPaths.contains(it, f.path) }; f.copy(path = replacements.getValue(root) + f.path.removePrefix(root), modifiedAt = s.now) }
        require(transformed.map { it.path }.distinct().size == transformed.size) { "Selected items have colliding names" }
        val retained = if (copy) s.entries else s.entries - affected.toSet()
        require(transformed.none { f -> retained.any { it.path == f.path } }) { "Destination already contains an item with this name" }
        fun remap(path: String): String = roots.firstOrNull { VirtualPaths.contains(it, path) }?.let { replacements.getValue(it) + path.removePrefix(it) } ?: path
        return s.copy(entries = retained + transformed, favorites = if (copy) s.favorites else s.favorites.map(::remap).toSet(), recents = if (copy) s.recents else s.recents.map(::remap))
    }
    override fun delete(paths: List<String>) = mutate("Deleted virtual items") { s ->
        val roots = selected(s, paths)
        fun removed(path: String) = roots.any { VirtualPaths.contains(it, path) }
        s.copy(entries = s.entries.filterNot { removed(it.path) }, favorites = s.favorites.filterNot(::removed).toSet(), recents = s.recents.filterNot(::removed))
    }
    override fun toggleFavorite(path: String) = mutate("Updated favorites") { s -> val p = file(s, path).path; s.copy(favorites = if (p in s.favorites) s.favorites - p else s.favorites + p) }
    override fun open(path: String) = mutate("Opened virtual item") { s -> val p = file(s, path).path; s.copy(recents = (listOf(p) + s.recents.filterNot { it == p }).take(30)) }
    override fun updateMetadata(path: String, owner: String, group: String, mode: String) = mutate("Saved virtual permissions") { s ->
        val f = file(s, path)
        require(owner.matches(Regex("[a-zA-Z_][a-zA-Z0-9_-]{0,31}")) && group.matches(Regex("[a-zA-Z_][a-zA-Z0-9_-]{0,31}"))) { "Invalid owner or group" }
        val octal = parseMode(mode)
        s.copy(entries = s.entries.map { if (it == f) it.copy(owner = owner, group = group, mode = octal, modifiedAt = s.now) else it })
    }
    override fun saveText(path: String, text: String) = mutate("Saved virtual text") { s ->
        val f = file(s, path); require(f.editable) { "This sample is not editable text" }; text(text)
        s.copy(entries = s.entries.map { if (it == f) it.copy(text = text, sizeBytes = text.toByteArray(Charsets.UTF_8).size.toLong(), modifiedAt = s.now) else it })
    }
    override fun enqueueUpload(destination: String, name: String, sizeBytes: Long, failAtPercent: Int?) = mutate("Queued simulated upload; no device bytes read") { s ->
        val dest = folder(s, destination).path; val p = VirtualPaths.child(dest, name); policy.mutablePath(s, p)
        require(sizeBytes in 0..10_737_418_240L) { "Sample size must be 0–10 GiB" }; require(failAtPercent == null || failAtPercent in 1..99)
        require(s.entry(p) == null) { "Destination name already exists" }
        addTransfer(s, FileTransfer("transfer-${s.nextTransferId}", name, TransferDirection.Upload, dest, sizeBytes, failAtPercent = failAtPercent))
    }
    override fun enqueueDownload(paths: List<String>) = mutate("Queued simulated download; no bytes exported") { s ->
        val roots = selected(s, paths, download = true); val bytes = s.entries.filter { f -> roots.any { VirtualPaths.contains(it, f.path) } }.sumOf { it.sizeBytes }
        addTransfer(s, FileTransfer("transfer-${s.nextTransferId}", if (roots.size == 1) file(s, roots.first()).name else "${roots.size} items", TransferDirection.Download, "/", bytes, sourcePaths = roots))
    }
    private fun addTransfer(s: FilesState, t: FileTransfer): FilesState {
        require(s.transfers.count { it.status in setOf(TransferStatus.Queued, TransferStatus.Running) } < 10) { "Ten active transfers maximum" }
        return s.copy(transfers = (s.transfers + t).takeLast(MAX_TRANSFERS), nextTransferId = s.nextTransferId + 1)
    }
    override fun advance(seconds: Long) = mutate("Advanced simulated transfers") { s ->
        require(seconds in 1..86400); var entries = s.entries
        val transfers = s.transfers.map { t ->
            if (t.status !in setOf(TransferStatus.Queued, TransferStatus.Running)) t else {
                val speed = 524288L
                val done = minOf(t.sizeBytes, t.transferredBytes + speed * seconds)
                when {
                    t.failAtPercent != null && done >= t.sizeBytes * t.failAtPercent / 100 -> t.copy(status = TransferStatus.Failed, speedBytesPerSecond = 0, error = "Simulated interruption; retry is available")
                    done == t.sizeBytes -> {
                        val target = VirtualPaths.child(t.destination, t.name)
                        val error = if (t.direction == TransferDirection.Upload) when {
                            entries.none { it.path == t.destination && it.directory } -> "Destination folder was removed"
                            entries.any { it.path == target } -> "Destination name already exists"
                            entries.size >= MAX_ENTRIES -> "Demo storage limit reached"
                            else -> null
                        } else if (t.sourcePaths.any { p -> entries.none { it.path == p } }) "Source item was removed" else null
                        if (error != null) t.copy(status = TransferStatus.Failed, speedBytesPerSecond = 0, error = error) else {
                            if (t.direction == TransferDirection.Upload) {
                                val kind = inferredKind(t.name)
                                val editable = kind in setOf(FileKind.Text, FileKind.Config, FileKind.Script, FileKind.Log)
                                entries = entries + VirtualFile(target, kind = kind, sizeBytes = t.sizeBytes, modifiedAt = s.now + seconds * 1000, text = if (editable) "# Simulated upload — no device bytes imported\n" else null, metadata = mapOf("origin" to "Simulated upload", "content" to "Metadata/sample only"))
                            }
                            t.copy(transferredBytes = done, status = TransferStatus.Completed, speedBytesPerSecond = 0)
                        }
                    }
                    else -> t.copy(transferredBytes = done, status = TransferStatus.Running, speedBytesPerSecond = speed)
                }
            }
        }
        s.copy(entries = entries, transfers = transfers, now = s.now + seconds * 1000)
    }
    override fun cancelTransfer(id: String) = mutate("Cancelled simulated transfer") { s ->
        val t = s.transfers.find { it.id == id } ?: error("Transfer not found")
        require(t.status in setOf(TransferStatus.Queued, TransferStatus.Running)) { "Transfer is not active" }
        s.copy(transfers = s.transfers.map { if (it == t) it.copy(status = TransferStatus.Cancelled, speedBytesPerSecond = 0) else it })
    }
    override fun retryTransfer(id: String) = mutate("Retry queued") { s ->
        val t = s.transfers.find { it.id == id } ?: error("Transfer not found")
        require(policy.transferVisible(s, t)) { "Storage volume unavailable" }
        require(t.status in setOf(TransferStatus.Failed, TransferStatus.Cancelled)) { "Only failed or cancelled transfers can retry" }
        require(s.transfers.count { it.status in setOf(TransferStatus.Queued, TransferStatus.Running) } < 10)
        s.copy(transfers = s.transfers.map { if (it == t) it.copy(status = TransferStatus.Queued, transferredBytes = 0, speedBytesPerSecond = 0, failAtPercent = null, error = null) else it })
    }
}

internal fun parseMode(input: String): String {
    if (input.matches(Regex("[0-7]{3}"))) return input
    if (input.matches(Regex("0[0-7]{3}"))) return input.takeLast(3)
    val value = if (input.length == 10 && input.first() in "d-") input.drop(1) else input
    require(value.length == 9) { "Use octal 755 or symbolic rwxr-xr-x" }
    return value.chunked(3).joinToString("") { chunk ->
        require(chunk[0] in "r-" && chunk[1] in "w-" && chunk[2] in "x-") { "Invalid symbolic mode" }
        ((if (chunk[0] == 'r') 4 else 0) + (if (chunk[1] == 'w') 2 else 0) + (if (chunk[2] == 'x') 1 else 0)).toString()
    }
}
