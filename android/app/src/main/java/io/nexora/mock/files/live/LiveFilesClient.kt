package io.nexora.mock.files.live

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

internal data class FileTarget(val locationId: String, val path: String = "")

internal data class LiveLocation(
    val id: String,
    val name: String,
    val mountPath: String,
    val fsType: String,
    val usedBytes: Long?,
    val totalBytes: Long?,
    val raid: String?,
    val readOnly: Boolean,
    val system: Boolean,
    val isHome: Boolean = false,
    val filesystemReadOnly: Boolean? = null,
    val mountId: Long? = null,
)

internal data class LiveShortcut(val label: String, val target: FileTarget)
internal data class LiveCatalog(
    val locations: List<LiveLocation>,
    val quickAccess: List<LiveShortcut>,
    val storageOverview: LiveStorageOverview? = null,
)

internal data class LiveStorageOverview(val mounts: List<LiveSystemMount>, val drives: List<LiveDrive>)
internal data class LiveSystemMount(val path: String, val fsType: String, val totalBytes: Long?, val usedBytes: Long?)
internal data class LivePartition(val name: String, val mounts: List<String>)
internal data class LiveDrive(
    val name: String, val model: String, val sizeBytes: Long?,
    val mounts: List<String>, val partitions: List<LivePartition>,
)

internal data class LiveEntry(
    val name: String,
    val path: String,
    val directory: Boolean,
    val sizeBytes: Long,
    val modifiedMs: Long,
    val permissions: String,
    val kind: RemoteEntryKind = if (directory) RemoteEntryKind.Directory else RemoteEntryKind.File,
    val ownerUid: Long? = null,
    val groupGid: Long? = null,
    val linkTarget: String? = null,
    val sizeKnown: Boolean = true,
)

internal enum class RemoteEntryKind { Directory, File, Link, Other }

internal enum class FileOrder(val query: String) { Name("name"), Size("size"), Modified("modified"), Type("type") }

internal data class LivePage(
    val directory: LiveEntry,
    val entries: List<LiveEntry>,
    val nextCursor: String?,
    val writable: Boolean,
    val canRename: Boolean = writable,
    val filesystemReadOnly: Boolean? = null,
)

internal class LiveFilesFailure(val code: String, message: String) : IOException(message)
internal data class LiveScan(val matches: List<LiveEntry>, val bytes: Long, val partial: Boolean)

internal data class LiveFileAccess(
    val username: String? = null,
    val uid: Long? = null,
    val gid: Long? = null,
    val owner: String? = null,
    val group: String? = null,
    val mode: Int? = null,
    val readOnly: Boolean? = null,
    val protected: Boolean = false,
    val canWrite: Boolean = false,
    val canChmod: Boolean = false,
    val acl: String? = null,
    val message: String? = null,
    val canRename: Boolean = false,
    val canDelete: Boolean = false,
    val canChown: Boolean = false,
    val ownerUid: Long? = null,
    val groupGid: Long? = null,
    val userGroup: String? = null,
    val mountPath: String? = null,
    val filesystem: String? = null,
    val identity: String? = null,
    val mountId: Long? = null,
    val groups: List<Long> = emptyList(),
    val groupNames: Map<Long, String> = emptyMap(),
)

internal enum class FileConflict(val value: String) { Ask("fail"), Replace("replace"), KeepBoth("keepBoth"), Skip("skip") }
internal data class LivePasteResult(val jobId: String? = null, val skipped: Boolean = false)
internal data class LiveFileJob(
    val id: String, val state: String, val operation: String, val message: String?,
    val bytes: Long, val total: Long? = null, val name: String? = null,
    val source: String? = null, val destination: String? = null, val updatedAt: Long? = null,
    val administrator: Boolean = false,
)

private fun managementUnavailable(): Nothing =
    throw LiveFilesFailure("helper_required", "Enable the Nexora Files helper on this server for safe file changes.")

private val noLocalTransfers = MutableStateFlow<List<LiveFileJob>>(emptyList())

internal interface FilesDataSource {
    val phoneTransfers: PhoneTransferQueue? get() = null
    val localTransfers: StateFlow<List<LiveFileJob>> get() = phoneTransfers?.jobs ?: noLocalTransfers
    suspend fun transferEndpoint(target: FileTarget, expected: LiveEntry? = null): TransferEndpoint = managementUnavailable()
    suspend fun enqueueDelete(target: FileTarget, expected: LiveEntry? = null): LivePasteResult = managementUnavailable()
    suspend fun enqueueSize(target: FileTarget): LivePasteResult = managementUnavailable()
    suspend fun enqueueExtract(target: FileTarget, entry: LiveEntry, conflict: FileConflict): LivePasteResult =
        managementUnavailable()
    suspend fun sizeJob(id: String): LiveFileJob = managementUnavailable()
    suspend fun cancelSize(id: String): LiveFileJob = managementUnavailable()
    suspend fun enqueueRecursiveMode(target: FileTarget, mode: Int, fileMode: Int): LivePasteResult = managementUnavailable()
    suspend fun enqueueRecursiveGroup(target: FileTarget, gid: Long): LivePasteResult = managementUnavailable()
    fun recordTransfer(transfer: LiveFileJob) = Unit
    suspend fun locations(): LiveCatalog
    suspend fun list(target: FileTarget, order: FileOrder, descending: Boolean, hidden: Boolean, cursor: String? = null): LivePage
    suspend fun stat(target: FileTarget): LiveEntry
    suspend fun mkdir(parent: FileTarget, name: String): LiveEntry
    suspend fun rename(target: FileTarget, name: String): LiveEntry
    val supportsContent: Boolean get() = false
    val supportsManagement: Boolean get() = false
    val administratorAccount: String? get() = null
    suspend fun adminAvailable(): Boolean = false
    suspend fun prepareAdmin(change: AdminFileChange): AdminFileRequest = managementUnavailable()
    suspend fun submitAdmin(request: AdminFileRequest, onPassword: () -> CharArray?): LiveFileJob = managementUnavailable()
    suspend fun diagnostics(target: FileTarget): LiveFileAccess = managementUnavailable()
    suspend fun createFile(parent: FileTarget, name: String): Unit = managementUnavailable()
    suspend fun chmod(target: FileTarget, mode: Int): Unit = managementUnavailable()
    suspend fun changeGroup(target: FileTarget, gid: Long): Unit = managementUnavailable()
    suspend fun delete(target: FileTarget): Unit = managementUnavailable()
    suspend fun paste(source: FileTarget, targetDir: FileTarget, move: Boolean,
        conflict: FileConflict = FileConflict.Ask): LivePasteResult = managementUnavailable()
    suspend fun upload(parent: FileTarget, name: String, input: java.io.InputStream, size: Long,
        progress: (Long, Long) -> Unit): Unit = managementUnavailable()
    suspend fun saveText(target: FileTarget, expected: LiveEntry, bytes: ByteArray,
        originalSha256: String? = null): Unit = managementUnavailable()
    suspend fun jobs(): List<LiveFileJob> = emptyList()
    suspend fun refreshPendingJobs(): Boolean = false
    suspend fun copyTo(target: FileTarget, expected: LiveEntry, output: java.io.OutputStream,
        limit: Long, progress: (Long, Long) -> Unit) {
        throw LiveFilesFailure("unsupported", "This connection does not support file contents.")
    }
    suspend fun exportTo(target: FileTarget, expected: LiveEntry, output: java.io.OutputStream, limit: Long,
        progress: (Long, Long) -> Unit): Unit = managementUnavailable()
    suspend fun scan(target: FileTarget, query: String?, hidden: Boolean): LiveScan {
        throw LiveFilesFailure("unsupported", "This connection does not support subfolder scans.")
    }
    fun cachedLocations(): LiveCatalog? = null
    fun cached(target: FileTarget, order: FileOrder, descending: Boolean, hidden: Boolean): LivePage? = null
}

internal class LiveFilesClient(
    private val request: suspend (String, JSONObject?) -> JSONObject,
) {
    suspend fun locations(): LiveCatalog = fetch("files/locations") { payload ->
        LiveCatalog(
            locations = payload.getJSONArray("locations").objects { location ->
                LiveLocation(
                    id = location.string("id"),
                    name = location.string("name"),
                    mountPath = location.string("mount_path"),
                    fsType = location.string("fs_type"),
                    usedBytes = location.nullable("used_bytes", JSONObject::integer),
                    totalBytes = location.nullable("total_bytes", JSONObject::integer),
                    raid = location.nullable("raid", JSONObject::string)?.takeIf { it.isNotEmpty() },
                    readOnly = location.boolean("read_only"),
                    system = location.boolean("system"),
                )
            },
            quickAccess = payload.getJSONArray("quick_access").objects { shortcut ->
                LiveShortcut(shortcut.string("label"), FileTarget(shortcut.string("location_id"), shortcut.string("path")))
            },
            storageOverview = payload.optJSONObject("storage_overview")?.let(::decodeStorageOverview),
        )
    }

    suspend fun list(
        target: FileTarget,
        order: FileOrder = FileOrder.Name,
        descending: Boolean = false,
        hidden: Boolean = false,
        cursor: String? = null,
    ): LivePage {
        val query = buildList {
            require(order != FileOrder.Type) { "Type sorting is available with native SFTP." }
            add("sort" to order.query)
            add("descending" to descending.toString())
            add("hidden" to hidden.toString())
            cursor?.let { add("cursor" to it) }
        }
        return fetch(queryPath("list", target, query)) { payload ->
            val directory = payload.getJSONObject("directory").entry()
            if (!directory.directory) throw JSONException("Expected directory metadata")
            LivePage(
                directory = directory,
                entries = payload.getJSONArray("entries").objects(JSONObject::entry),
                nextCursor = payload.nullable("next_cursor", JSONObject::string),
                writable = payload.boolean("writable"),
            )
        }
    }

    suspend fun info(target: FileTarget): LiveEntry =
        fetch(queryPath("info", target), decode = JSONObject::entryEnvelope)

    suspend fun mkdir(parent: FileTarget, name: String): LiveEntry = change("mkdir", parent, name)

    suspend fun rename(target: FileTarget, name: String): LiveEntry = change("rename", target, name)

    private suspend fun change(action: String, target: FileTarget, name: String): LiveEntry {
        if (!validLiveFileName(name)) throw LiveFilesFailure("invalid_name", "Enter a valid file or folder name.")
        val body = JSONObject()
            .put("location_id", target.locationId)
            .put("path", target.path)
            .put("name", name)
        return fetch("files/$action", body, JSONObject::entryEnvelope)
    }

    private suspend fun <T> fetch(
        path: String,
        body: JSONObject? = null,
        decode: (JSONObject) -> T,
    ): T = try {
        decode(request(path, body))
    } catch (_: JSONException) {
        throw LiveFilesFailure("invalid_response", "The server returned an invalid Files response.")
    }

    private fun queryPath(action: String, target: FileTarget, options: List<Pair<String, String>> = emptyList()): String {
        val fields = listOf("location_id" to target.locationId, "path" to target.path) + options
        val query = fields.joinToString("&") { (key, value) -> "$key=${URLEncoder.encode(value, "UTF-8")}" }
        return "files/$action?$query"
    }
}

private fun decodeStorageOverview(payload: JSONObject) = LiveStorageOverview(
    mounts = payload.getJSONArray("mounts").objects {
        LiveSystemMount(it.string("path"), it.string("fs_type"),
            it.nullable("total_bytes", JSONObject::integer), it.nullable("used_bytes", JSONObject::integer))
    },
    drives = payload.getJSONArray("drives").objects { drive ->
        LiveDrive(drive.string("name"), drive.string("model"), drive.nullable("size_bytes", JSONObject::integer),
            drive.getJSONArray("mounts").strings(), drive.getJSONArray("partitions").objects { partition ->
                LivePartition(partition.string("name"), partition.getJSONArray("mounts").strings())
            })
    },
)

private fun JSONArray.strings(): List<String> = List(length()) { getString(it) }

internal fun validLiveFileName(name: String): Boolean =
    name.isNotEmpty() && name != "." && name != ".." && name == name.trim() &&
        name.none { it == '/' || it == '\\' || it.isISOControl() } &&
        Charsets.UTF_8.newEncoder().canEncode(name) && name.toByteArray(Charsets.UTF_8).size <= 255

private fun JSONObject.entryEnvelope(): LiveEntry = getJSONObject("entry").entry()

private fun JSONObject.entry(): LiveEntry {
    val directory = when (string("type")) {
        "directory" -> true
        "file" -> false
        else -> throw JSONException("Unknown entry type")
    }
    val size = integer("size_bytes")
    if (size < 0) throw JSONException("Negative entry size")
    return LiveEntry(string("name"), string("path"), directory, size, integer("modified_ms"), string("permissions"))
}

internal fun JSONObject.string(key: String): String =
    get(key) as? String ?: throw JSONException("Expected a string for $key")

internal fun JSONObject.boolean(key: String): Boolean =
    get(key) as? Boolean ?: throw JSONException("Expected a boolean for $key")

internal fun JSONObject.integer(key: String): Long = when (val value = get(key)) {
    is Int -> value.toLong()
    is Long -> value
    else -> throw JSONException("Expected an integer for $key")
}

private fun <T> JSONObject.nullable(key: String, decode: JSONObject.(String) -> T): T? =
    if (get(key) === JSONObject.NULL) null else decode(key)

internal fun <T> JSONArray.objects(decode: (JSONObject) -> T): List<T> =
    List(length()) { index -> decode(getJSONObject(index)) }
