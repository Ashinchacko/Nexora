package io.nexora.mock.files.data

import kotlinx.coroutines.flow.StateFlow

/** Virtual paths only: never pass these values to an OS filesystem API. */
object VirtualPaths {
    fun canonical(path: String): String {
        require(path.startsWith('/') && path.length <= 1024 && path.none { it.code < 32 || it == '\\' }) { "Use an absolute virtual path" }
        val parts = mutableListOf<String>()
        path.split('/').forEach { part -> when (part) {
            "", "." -> Unit
            ".." -> { require(parts.isNotEmpty()) { "Cannot escape virtual root" }; parts.removeAt(parts.lastIndex) }
            else -> { require(part.length <= 120); parts.add(part) }
        } }
        return "/" + parts.joinToString("/")
    }
    fun name(name: String): String {
        require(name.isNotBlank() && name.length <= 120 && name !in listOf(".", "..") && name.none { it == '/' || it == '\\' || it.code < 32 }) { "Invalid name" }
        return name
    }
    fun child(parent: String, name: String) = canonical(parent).trimEnd('/') + "/" + name(name)
    fun parent(path: String): String = canonical(path).substringBeforeLast('/').ifEmpty { "/" }
    fun contains(parent: String, path: String) = path == parent || path.startsWith(parent.trimEnd('/') + "/")
}

enum class FileKind { Folder, Text, Config, Script, Log, Image, Archive, Media, Binary }
data class VirtualFile(
    val path: String,
    val directory: Boolean = false,
    val kind: FileKind = if (directory) FileKind.Folder else FileKind.Text,
    val sizeBytes: Long = 0,
    val modifiedAt: Long = 1796736000000L,
    val owner: String = "alex",
    val group: String = "users",
    val mode: String = if (directory) "755" else "644",
    val text: String? = null,
    val metadata: Map<String, String> = emptyMap()
) {
    val name: String get() = if (path == "/") "/" else path.substringAfterLast('/')
    val parentPath: String get() = VirtualPaths.parent(path)
    val symbolicMode: String get() = (if (directory) "d" else "-") + mode.takeLast(3).flatMap { digit ->
        val bits = digit.digitToInt(); listOf(if (bits and 4 != 0) 'r' else '-', if (bits and 2 != 0) 'w' else '-', if (bits and 1 != 0) 'x' else '-')
    }.joinToString("")
    val editable: Boolean get() = kind in setOf(FileKind.Text, FileKind.Config, FileKind.Script, FileKind.Log)
}
enum class TransferDirection { Upload, Download }
enum class TransferStatus { Queued, Running, Completed, Failed, Cancelled }
data class FileTransfer(
    val id: String,
    val name: String,
    val direction: TransferDirection,
    val destination: String,
    val sizeBytes: Long,
    val transferredBytes: Long = 0,
    val status: TransferStatus = TransferStatus.Queued,
    val speedBytesPerSecond: Long = 0,
    val failAtPercent: Int? = null,
    val error: String? = null,
    val sourcePaths: List<String> = emptyList()
) {
    val progress: Float get() = if (sizeBytes == 0L) if (status == TransferStatus.Completed) 1f else 0f else (transferredBytes.toDouble() / sizeBytes).toFloat()
    val remainingSeconds: Long? get() = if (speedBytesPerSecond > 0) (sizeBytes - transferredBytes + speedBytesPerSecond - 1) / speedBytesPerSecond else null
}
/** Trusted owner-supplied virtual mount description; never parsed from an OS/user command. */
data class FileVolume(val id: String, val name: String, val path: String, val available: Boolean, val detail: String)
data class FilesState(
    val entries: List<VirtualFile>,
    val favorites: Set<String> = emptySet(),
    val recents: List<String> = emptyList(),
    val transfers: List<FileTransfer> = emptyList(),
    val now: Long = 1796736000000L,
    val nextTransferId: Long = 1,
    /** Read-only projection; not saved as authority in the virtual filesystem snapshot. */
    val volumes: List<FileVolume> = emptyList(),
) {
    fun children(path: String) = VirtualPaths.canonical(path).let { canonical -> entries.filter { it.path != "/" && it.parentPath == canonical } }
    fun entry(path: String) = VirtualPaths.canonical(path).let { canonical -> entries.find { it.path == canonical } }
}
data class FileResult(val success: Boolean, val message: String)
/** Store values are bounded versioned JSON, scoped by stable profile id. Implementations must not interpret virtual paths. */
interface FilesStore { fun load(profileId: String): String?; fun save(profileId: String, value: String) }
class MemoryFilesStore : FilesStore {
    private val values = mutableMapOf<String, String>()
    override fun load(profileId: String) = values[profileId]
    override fun save(profileId: String, value: String) { values[profileId] = value }
}
interface FilesRepository {
    val state: StateFlow<FilesState>
    fun createFolder(parent: String, name: String): FileResult
    fun createFile(parent: String, name: String, text: String = ""): FileResult
    fun rename(path: String, name: String): FileResult
    fun copy(paths: List<String>, destination: String): FileResult
    fun move(paths: List<String>, destination: String): FileResult
    fun delete(paths: List<String>): FileResult
    fun toggleFavorite(path: String): FileResult
    fun open(path: String): FileResult
    fun updateMetadata(path: String, owner: String, group: String, mode: String): FileResult
    fun saveText(path: String, text: String): FileResult
    fun enqueueUpload(destination: String, name: String, sizeBytes: Long, failAtPercent: Int? = null): FileResult
    fun enqueueDownload(paths: List<String>): FileResult
    fun advance(seconds: Long = 1): FileResult
    fun cancelTransfer(id: String): FileResult
    fun retryTransfer(id: String): FileResult
}
