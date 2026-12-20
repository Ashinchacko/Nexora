package io.nexora.mock.files.live

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import io.nexora.mock.ssh.SftpConnection
import io.nexora.mock.ssh.SftpKind
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import org.json.JSONObject

/** Each run owns an independent, authenticated connection. Only acknowledged bytes advance the ledger. */
internal class PhoneTransferRun(
    private val resolver: ContentResolver,
    private val ledger: TransferLedger,
    private val ssh: SftpConnection,
    private val check: () -> Unit,
    private val save: (PhoneTransfer) -> Unit,
) {
    private fun request(op: String, fields: JSONObject, body: ((java.io.OutputStream) -> Unit)? = null): JSONObject {
        check()
        return ssh.files(op, fields, body).also { check() }
    }

    fun execute(item: PhoneTransfer): PhoneTransfer = when {
        item.cleanup -> discard(item)
        item.upload -> upload(item)
        else -> download(item)
    }

    private fun discard(item: PhoneTransfer): PhoneTransfer {
        try {
            if (item.upload && item.sha256 != null) {
                val reply = request("upload_cancel", item.uploadId())
                val state = item.verifyUpload(reply)
                if (state in setOf("succeeded", "skipped")) return item.copy(state = state, offset = item.size)
                if (state != "cancelled") transferChanged()
            }
            if (item.archive) request("archive_release", item.jobId())
        } catch (failure: LiveFilesFailure) {
            if (failure.code != "not_found") throw failure
        }
        if (!item.upload && ledger.part(item).exists() && !ledger.part(item).delete()) throw IOException()
        return if (!item.restart) item.copy(state = "cancelled")
        else PhoneTransfer(upload = item.upload, name = item.name, remote = item.remote, uri = item.uri,
            archive = item.archive, tree = item.tree, sourceTree = item.sourceTree, parentKey = item.parentKey,
            size = if (item.archive) 0 else item.size)
    }

    private fun input(uri: String) = resolver.openInputStream(Uri.parse(uri)) ?: throw IOException()

    private fun upload(item: PhoneTransfer): PhoneTransfer {
        var current = item
        if (current.sha256 == null) {
            val hash = input(item.uri).use { it.hashBytes(item.size, check) }
            current = item.copy(sha256 = hash)
            save(current)
        }
        val info = request("upload_begin", item.remoteFields().put("transferId", item.id)
            .put("size", item.size).put("sha256", current.sha256).put("conflict", "fail")
            .apply { item.parentKey?.let { put("parentKey", it) } })
        val state = current.verifyUpload(info)
        if (state != "running") return current.copy(state = state, offset = info.integer("offset"))
        val offset = info.integer("offset")
        if (offset < current.offset) transferChanged()
        if (item.sha256 != null && input(item.uri).use { it.hashBytes(item.size, check) } != item.sha256) transferChanged()
        input(item.uri).use { stream ->
            if (stream.hashBytes(offset, check, exact = false) != info.string("prefixSha256")) transferChanged()
            current = current.copy(offset = offset)
            save(current)
            val buffer = ByteArray(BLOCK_BYTES)
            while (current.offset < item.size) {
                val length = minOf(buffer.size.toLong(), item.size - current.offset).toInt()
                stream.readBlock(buffer, length, check)
                val digest = sha256().run { update(buffer, 0, length); digest().hex() }
                val fields = item.uploadId().put("offset", current.offset).put("size", length).put("sha256", digest)
                val response = request("upload_chunk", fields) { output ->
                    var sent = 0
                    while (sent < length) {
                        check()
                        val bytes = minOf(length - sent, 64 * 1024)
                        output.write(buffer, sent, bytes)
                        sent += bytes
                    }
                }
                if (current.verifyUpload(response) != "running" || response.integer("offset") != current.offset + length) {
                    transferChanged()
                }
                current = current.copy(offset = current.offset + length, failures = 0)
                save(current)
            }
            if (stream.read() != -1) transferChanged()
        }
        val finish = current.verifyUpload(request("upload_finish", item.uploadId()))
        if (finish != "succeeded" && finish != "skipped") transferChanged()
        return current.copy(state = finish)
    }

    private fun download(item: PhoneTransfer): PhoneTransfer {
        if (item.publishing) {
            // We may have died after closing the provider stream. Never truncate a possibly changed output.
            val document = item.document ?: publicationUncertain()
            if (input(document).use { it.hashBytes(item.size, check) } != item.sha256) publicationUncertain()
            return finishDownload(item)
        }
        val info = if (item.archive) {
            val job = request("zip", item.remoteFields().put("jobId", item.id)).getJSONObject("job")
            if (job.string("jobId") != item.id) transferChanged()
            when (job.string("status")) {
                "queued", "running" -> return item.copy(state = "waiting", nextTry = System.currentTimeMillis() + 3_000)
                "succeeded" -> Unit
                else -> throw LiveFilesFailure("zip_failed", "The server could not prepare the ZIP. Check Transfers.")
            }
            request("archive", item.jobId())
        } else request("download_info", item.remoteFields())
        val path = info.string("path")
        val size = info.integer("size")
        val hash = info.string("sha256")
        val identity = info.string("identity")
        if (item.archive) {
            if (path != "${ssh.realpath(ssh.home()).trimEnd('/')}/.nexora-files/${item.id}.zip") transferChanged()
        } else if (item.remote.path != path || identity != item.remote.identity) transferChanged()
        item.verifyDownload(size, hash)
        if (ssh.realpath(path) != path || ssh.lstat(path).let { it.kind != SftpKind.File || it.size != size }) transferChanged()
        var current = item.copy(size = size, sha256 = hash)
        save(current)
        val staging = ledger.part(item)
        stageDownload(staging, current, check, read = { offset, receive ->
            ssh.read(path, offset) { receive(it) }
        }) { checkpoint ->
            current = checkpoint
            save(checkpoint)
        }
        val after = if (item.archive) request("archive", item.jobId()) else request("inspect", item.remoteFields())
        if (after.string("identity") != identity) transferChanged()
        return publish(current, staging)
    }

    private fun publish(item: PhoneTransfer, staging: File): PhoneTransfer {
        check()
        val uri = Uri.parse(item.uri)
        // Record intent before creating a child. A provider may commit creation before returning its URI.
        var current = item.copy(publishing = true, document = item.uri.takeUnless { item.tree })
        save(current)
        val document = if (item.tree) {
            val root = DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
            DocumentsContract.createDocument(resolver, root,
                if (item.archive) "application/zip" else "application/octet-stream", item.name) ?: throw IOException()
        } else uri
        current = current.copy(document = document.toString())
        save(current)
        check()
        if (input(document.toString()).use { it.read() } != -1) publicationUncertain()
        val output = resolver.openOutputStream(document, "wt") ?: throw IOException()
        output.use { dest ->
            staging.inputStream().use { source ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    check()
                    val n = source.read(buffer)
                    if (n < 0) break
                    dest.write(buffer, 0, n)
                }
            }
        }
        if (input(document.toString()).use { it.hashBytes(item.size, check) } != item.sha256) publicationUncertain()
        return finishDownload(current)
    }

    private fun finishDownload(item: PhoneTransfer): PhoneTransfer {
        if (item.archive) request("archive_release", item.jobId())
        return item.copy(state = "succeeded", publishing = false)
    }

    private fun publicationUncertain(): Nothing = throw LiveFilesFailure("publication",
        "Check the Android destination. It may already contain data. Cancel and choose a new document to save again.")

    private fun PhoneTransfer.jobId() = JSONObject().put("jobId", id)
    private fun PhoneTransfer.uploadId() = JSONObject().put("transferId", id)
    private fun PhoneTransfer.remoteFields() = JSONObject().put("path", remote.path).put("mountId", remote.mountId)
        .apply { if (!upload) put("identity", remote.identity) }
}

internal fun PhoneTransfer.verifyUpload(response: JSONObject): String {
    val status = response.string("status")
    val bytes = response.integer("offset")
    if (response.string("transferId") != id || response.string("path") != remote.path ||
        response.integer("mountId") != remote.mountId || response.integer("size") != size ||
        response.string("sha256") != sha256 || bytes !in 0..size ||
        status !in setOf("running", "succeeded", "skipped", "cancelled") ||
        status == "succeeded" && bytes != size) transferChanged()
    return status
}

internal fun PhoneTransfer.verifyDownload(total: Long, hash: String) {
    if (total !in 0..MAX_TRANSFER_SIZE || !HASH.matches(hash) ||
        (!archive || sha256 != null) && size != total || sha256 != null && sha256 != hash) transferChanged()
}

internal fun stageDownload(
    file: File, item: PhoneTransfer, check: () -> Unit,
    read: (Long, (InputStream) -> Unit) -> Unit, save: (PhoneTransfer) -> Unit,
) {
    val block = ByteArray(BLOCK_BYTES)
    val full = sha256()
    RandomAccessFile(file, "rw").use { part ->
        if (part.length() < item.offset) transferChanged()
        var prefix: String? = null
        var position = 0L
        while (position < item.offset) {
            check()
            val length = minOf(item.offset - position, block.size.toLong()).toInt()
            part.readFully(block, 0, length)
            prefix = nextPrefix(prefix, block, length)
            full.update(block, 0, length)
            position += length
        }
        if (prefix != item.prefix) transferChanged()
        // A crash after fsync and before the ledger rename can leave an unacknowledged tail.
        if (part.length() != item.offset) part.setLength(item.offset)
        if (position < item.size) read(position) { stream ->
            while (position < item.size) {
                val length = minOf(item.size - position, block.size.toLong()).toInt()
                stream.readBlock(block, length, check)
                part.write(block, 0, length)
                part.fd.sync()
                full.update(block, 0, length)
                prefix = nextPrefix(prefix, block, length)
                position += length
                save(item.copy(offset = position, prefix = prefix, failures = 0))
            }
            if (stream.read() != -1) transferChanged()
        }
        if (full.digest().hex() != item.sha256) transferChanged()
    }
}
