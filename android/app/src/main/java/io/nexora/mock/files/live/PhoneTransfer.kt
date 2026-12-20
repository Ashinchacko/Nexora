package io.nexora.mock.files.live

import io.nexora.mock.auth.Pairing
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal const val BLOCK_BYTES = 2 * 1024 * 1024
internal const val MAX_TRANSFER_SIZE = 64L * 1024 * 1024 * 1024
internal data class TransferEndpoint(val path: String, val mountId: Long, val identity: String?)
internal enum class TransferAction { Pause, Resume, Cancel, Retry, Restart }

internal data class PhoneTransfer(
    val id: String = UUID.randomUUID().toString(),
    val upload: Boolean,
    val archive: Boolean = false,
    val name: String,
    val remote: TransferEndpoint,
    val uri: String,
    val tree: Boolean = false,
    val sourceTree: String? = null,
    val parentKey: String? = null,
    val document: String? = null,
    val publishing: Boolean = false,
    val size: Long,
    val offset: Long = 0,
    val sha256: String? = null,
    val prefix: String? = null,
    val state: String = "queued",
    val error: String? = null,
    val created: Long = System.currentTimeMillis(),
    val updated: Long = created,
    val nextTry: Long = 0,
    val failures: Int = 0,
    val cleanup: Boolean = false,
    val restart: Boolean = false,
) {
    val grantUri get() = sourceTree ?: uri
    val terminal get() = state in setOf("succeeded", "cancelled", "skipped")
    val pending get() = state in setOf("queued", "running", "waiting", "cancelling", "restarting")
    val actions: List<TransferAction> get() = buildList {
        if (terminal || cleanup && pending) return@buildList
        if (pending && !publishing) add(TransferAction.Pause)
        if (state == "paused") add(TransferAction.Resume)
        if (state == "failed" || state == "blocked") add(TransferAction.Retry)
        if (!pending && !publishing && !cleanup) add(TransferAction.Restart)
        if (!publishing || !pending) add(TransferAction.Cancel)
    }

    fun change(action: TransferAction): PhoneTransfer {
        require(action in actions)
        val next = when (action) {
            TransferAction.Pause -> copy(state = "paused")
            TransferAction.Resume, TransferAction.Retry -> copy(state = "queued")
            TransferAction.Restart -> copy(state = "restarting", cleanup = true, restart = true)
            TransferAction.Cancel -> copy(state = "cancelling", cleanup = true, restart = false)
        }
        return next.copy(error = null, failures = 0, nextTry = 0)
    }

    fun job() = LiveFileJob(id, state, if (upload) "upload" else "download",
        error ?: when {
            publishing && pending -> "Saving on Android"
            cleanup && pending -> if (restart) "Preparing to restart" else "Checking cancellation"
            archive && sha256 == null && pending -> "Preparing ZIP on the server"
            upload && sha256 == null && state == "running" -> "Checking the Android source"
            else -> null
        }, offset, size.takeIf { !archive || sha256 != null }, name)

    fun encode() = JSONObject().put("id", id).put("upload", upload).put("archive", archive)
        .put("name", name).put("path", remote.path).put("mount", remote.mountId).put("identity", remote.identity)
        .put("uri", uri).put("tree", tree).put("sourceTree", sourceTree).put("parentKey", parentKey).put("document", document).put("publishing", publishing)
        .put("size", size).put("offset", offset).put("sha256", sha256).put("prefix", prefix)
        .put("state", state).put("error", error).put("created", created).put("updated", updated)
        .put("nextTry", nextTry).put("failures", failures).put("cleanup", cleanup).put("restart", restart)

    companion object {
        fun decode(row: JSONObject): PhoneTransfer = with(row) {
            PhoneTransfer(
                id = string("id"), upload = boolean("upload"), archive = boolean("archive"), name = string("name"),
                remote = TransferEndpoint(string("path"), integer("mount"), opt("identity") as? String),
                uri = string("uri"), tree = boolean("tree"), sourceTree = opt("sourceTree") as? String,
                parentKey = opt("parentKey") as? String, document = opt("document") as? String,
                publishing = boolean("publishing"), size = integer("size"), offset = integer("offset"),
                sha256 = opt("sha256") as? String, prefix = opt("prefix") as? String,
                state = string("state"), error = opt("error") as? String, created = integer("created"),
                updated = integer("updated"), nextTry = integer("nextTry"), failures = getInt("failures"),
                cleanup = boolean("cleanup"), restart = boolean("restart"),
            ).also {
                require(UUID.fromString(it.id).toString() == it.id && it.size in 0..MAX_TRANSFER_SIZE && it.offset in 0..it.size)
                require(SftpPathPolicy.allowed(it.remote.path) && it.remote.mountId > 0 && it.uri.startsWith("content://"))
                require(it.sourceTree == null || it.upload && it.sourceTree.startsWith("content://") && it.parentKey != null)
                require(it.parentKey == null || it.upload && FOLDER_INODE_KEY.matches(it.parentKey))
                require(it.document == null || it.document.startsWith("content://"))
                require(!it.upload || !it.archive && !it.tree && validLiveFileName(it.name))
                require(it.upload || !it.remote.identity.isNullOrEmpty())
                require(it.sha256 == null || HASH.matches(it.sha256))
                require(it.prefix == null || HASH.matches(it.prefix))
                require(it.offset == 0L || it.sha256 != null && (it.upload || it.prefix != null))
                require(it.terminal || it.pending || it.state in setOf("paused", "failed", "blocked"))
            }
        }
    }
}

// The ledger contains no session IDs, bearer tokens, SSH secrets or credentials.
internal class TransferLedger(base: File, pairing: Pairing) {
    private val scope = with(requireNotNull(pairing.ssh)) {
        listOf(pairing.address, pairing.fingerprint, username, port, hostKeyFingerprint).joinToString("|")
    }
    private val directory = File(base, "file-transfers/" + digest(scope.toByteArray()))
    private val file = File(directory, "queue.json")
    fun part(item: PhoneTransfer) = File(directory, "${item.id}.part")

    // Persisted provider grants are application-wide, even when pairings have separate ledgers.
    fun usedElsewhere(uri: String): Boolean = runCatching {
        directory.parentFile?.listFiles()?.any { other ->
            val ledger = File(other, "queue.json")
            if (other == directory || !ledger.isFile) return@any false
            require(ledger.length() in 1..MAX_BYTES)
            JSONObject(ledger.readText()).getJSONArray("items").objects(PhoneTransfer::decode)
                .any { it.grantUri == uri && !it.terminal }
        } ?: true
    }.getOrDefault(true)

    fun load(): List<PhoneTransfer> {
        if (!file.exists()) return emptyList()
        require(file.length() in 1..MAX_BYTES)
        val root = JSONObject(file.readText())
        require(root.integer("version") == 1L && root.string("scope") == scope)
        val entries = root.getJSONArray("items")
        require(entries.length() <= MAX_ITEMS)
        return entries.objects(PhoneTransfer::decode).also { records ->
            require(records.distinctBy { it.id }.size == records.size)
        }
    }

    fun save(tasks: List<PhoneTransfer>) {
        require(tasks.size <= MAX_ITEMS)
        val bytes = JSONObject().put("version", 1).put("scope", scope)
            .put("items", JSONArray(tasks.map(PhoneTransfer::encode))).toString().toByteArray()
        require(bytes.size <= MAX_BYTES)
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Could not open the transfer folder.")
        val temp = File(directory, "queue.new")
        FileOutputStream(temp).use { it.write(bytes); it.fd.sync() }
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    companion object {
        const val MAX_ITEMS = 128
        private const val MAX_BYTES = 4L * 1024 * 1024
    }
}

internal val HASH = Regex("[0-9a-f]{64}")
internal fun sha256(): MessageDigest = MessageDigest.getInstance("SHA-256")
internal fun ByteArray.hex() = joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
internal fun digest(bytes: ByteArray): String = sha256().digest(bytes).hex()
internal fun transferChanged(): Nothing = throw LiveFilesFailure("file_changed",
    "File contents or identity changed. Check the source and start a new transfer.")

internal fun InputStream.readBlock(buffer: ByteArray, length: Int, check: () -> Unit) {
    var at = 0
    while (at < length) {
        check()
        val read = read(buffer, at, minOf(length - at, 64 * 1024))
        if (read <= 0) transferChanged()
        at += read
    }
}

internal fun InputStream.hashBytes(size: Long, check: () -> Unit, exact: Boolean = true): String {
    val hash = sha256()
    val block = ByteArray(64 * 1024)
    var remaining = size
    while (remaining > 0) {
        val count = minOf(remaining, block.size.toLong()).toInt()
        readBlock(block, count, check)
        hash.update(block, 0, count)
        remaining -= count
    }
    if (exact && read() != -1) transferChanged()
    return hash.digest().hex()
}

// Fixed block boundaries allow a constant-size checkpoint without serializing provider-specific digest internals.
internal fun nextPrefix(previous: String?, bytes: ByteArray, count: Int): String = sha256().run {
    previous?.let { update(it.toByteArray()) }
    update(bytes, 0, count)
    digest().hex()
}
