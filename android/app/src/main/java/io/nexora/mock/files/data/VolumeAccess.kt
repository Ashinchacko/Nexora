package io.nexora.mock.files.data

/** Private entries live through unmounts. Only this fresh projection is exposed to browsing and search. */
internal class VolumeAccess(volumes: List<FileVolume>, private val enabled: Boolean) {
    private val declared = volumes.associateBy { it.path }
    init {
        require(volumes.size <= 32 && declared.size == volumes.size && volumes.map { it.id }.distinct().size == volumes.size)
        require(volumes.all { it.id.matches(Regex("[A-Za-z0-9_-]{1,80}")) && it.path.matches(Regex("/mnt/[A-Za-z0-9_-]{1,80}")) })
    }
    private companion object { const val OWNER = "nexoraVolumeId" }
    private fun root(path: String): String? {
        val p = VirtualPaths.canonical(path)
        return if (p.startsWith("/mnt/")) "/mnt/" + p.removePrefix("/mnt/").substringBefore('/') else null
    }
    private fun managed(s: FilesState, root: String) = root in declared || s.entry(root)?.metadata?.containsKey(OWNER) == true || (enabled && (root == "/mnt/data" || root.matches(Regex("/mnt/array-[0-9]+"))))
    fun readable(s: FilesState, path: String): Boolean {
        val root = root(path) ?: return true
        if (!managed(s, root)) return true
        val v = declared[root] ?: return false
        return v.available && s.entry(root)?.let { it.directory && it.metadata[OWNER] == v.id } == true
    }
    fun access(s: FilesState, path: String) { require(readable(s, path)) { "Storage volume is unavailable" } }
    fun mutablePath(s: FilesState, path: String) {
        val p = VirtualPaths.canonical(path); access(s, p)
        require(!(enabled && p == "/mnt") && !(root(p) == p && managed(s, p))) { "Mount locations are managed by Storage" }
    }
    fun downloadAllowed(s: FilesState, path: String) = VirtualPaths.canonical(path).let { p -> p != "/" && !(enabled && p == "/mnt") && readable(s, p) }
    fun transferVisible(s: FilesState, t: FileTransfer): Boolean = if (t.direction == TransferDirection.Upload) {
        val target = VirtualPaths.child(t.destination, t.name)
        readable(s, t.destination) && readable(s, target) && runCatching { mutablePath(s, target) }.isSuccess
    } else t.sourcePaths.isNotEmpty() && t.sourcePaths.all { downloadAllowed(s, it) }
    fun prepare(s: FilesState): FilesState {
        var entries = s.entries
        if (enabled && s.entry("/mnt") == null && entries.size < PersistentFilesRepository.MAX_ENTRIES) entries = entries + VirtualFile("/mnt", directory = true, modifiedAt = s.now)
        if (entries.any { it.path == "/mnt" && it.directory }) for (v in declared.values) {
            // Never adopt pre-existing ordinary contents or a different volume identity.
            if (v.available && entries.none { it.path == v.path } && entries.size < PersistentFilesRepository.MAX_ENTRIES)
                entries = entries + VirtualFile(v.path, directory = true, modifiedAt = s.now, metadata = mapOf(OWNER to v.id))
        }
        val prepared = s.copy(entries = entries)
        return prepared.copy(transfers = prepared.transfers.map { t -> if (t.status in setOf(TransferStatus.Queued, TransferStatus.Running) && !transferVisible(prepared, t)) t.copy(status = TransferStatus.Failed, speedBytesPerSecond = 0, error = "Storage volume became unavailable; retry after remount") else t })
    }
    fun visible(s: FilesState): FilesState {
        if (!enabled && s.entries.none { OWNER in it.metadata }) return s
        return s.copy(entries = s.entries.filter { readable(s, it.path) }, favorites = s.favorites.filter { readable(s, it) }.toSet(), recents = s.recents.filter { readable(s, it) },
            transfers = s.transfers.filter { transferVisible(s, it) }, volumes = declared.values.filter { it.available && readable(s, it.path) })
    }
}
