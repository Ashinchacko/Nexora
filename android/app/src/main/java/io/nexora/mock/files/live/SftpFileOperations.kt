package io.nexora.mock.files.live

import io.nexora.mock.ssh.SftpConnection
import java.io.OutputStream
import org.json.JSONException
import org.json.JSONObject

internal data class SshMount(
    val path: String, val id: Long, val filesystem: String, val readOnly: Boolean, val protected: Boolean,
)

internal fun SftpConnection.files(
    op: String,
    fields: JSONObject = JSONObject(),
    body: ((OutputStream) -> Unit)? = null,
): JSONObject {
    val response = try {
        val timeout = when (op) {
            "copy", "move", "delete", "write", "download_info", "upload_begin", "upload_status", "upload_finish" -> 600L
            "upload_chunk" -> 120L
            else -> 25L
        }
        JSONObject(filesRequest(fields.put("op", op).toString().toByteArray(Charsets.UTF_8), timeout, body))
    } catch (_: JSONException) {
        throw LiveFilesFailure("invalid_response", "The server returned an invalid file operation response.")
    }
    if (!response.optBoolean("ok")) {
        val code = when (val value = response.optString("code")) {
            "denied" -> "permission_denied"
            "readonly" -> "read_only"
            "missing" -> "not_found"
            "changed" -> "file_changed"
            "invalid" -> "invalid_path"
            else -> value.ifBlank { "operation_failed" }
        }
        throw LiveFilesFailure(code, response.optString("message").take(800).ifBlank { "The server could not complete the file operation." })
    }
    return response
}

private fun JSONObject.text(key: String): String? =
    (opt(key) as? String)?.take(2048)?.takeUnless(String::isBlank)

private fun JSONObject.number(key: String): Long? =
    (opt(key) as? Number)?.toLong()?.takeIf { it >= 0 }

internal fun JSONObject.sshMounts(): List<SshMount> {
    val mounts = optJSONArray("mounts") ?: return emptyList()
    return (0 until minOf(mounts.length(), 4096)).mapNotNull { index ->
        val row = mounts.optJSONObject(index) ?: return@mapNotNull null
        val mount = row.text("mount")?.takeIf(SftpPathPolicy::allowed) ?: return@mapNotNull null
        val id = row.number("mountId") ?: return@mapNotNull null
        SshMount(mount, id, row.text("fs").orEmpty(), row.optBoolean("readOnly"), row.optBoolean("protected"))
    }.distinctBy(SshMount::path)
}

internal fun JSONObject.sshAccess(): LiveFileAccess = LiveFileAccess(
    username = text("user"),
    uid = number("uid"),
    gid = number("gid"),
    owner = text("owner"),
    group = text("group"),
    mode = text("mode")?.toIntOrNull(8),
    readOnly = opt("readOnly") as? Boolean,
    protected = optBoolean("protected"),
    canWrite = optBoolean("canCreate"),
    canChmod = optBoolean("canChmod"),
    acl = text("acl"),
    message = text("message"),
    canRename = optBoolean("canRename"),
    canDelete = optBoolean("canDelete"),
    canChown = optBoolean("canChown"),
    ownerUid = number("ownerUid"),
    groupGid = number("ownerGid"),
    userGroup = text("userGroup"),
    mountPath = text("mount"),
    filesystem = text("fs"),
    identity = text("identity"),
    mountId = number("mountId"),
    groups = optJSONArray("groups")?.let { values ->
        (0 until minOf(values.length(), 128)).mapNotNull { (values.opt(it) as? Number)?.toLong()?.takeIf { id -> id >= 0 } }
    }.orEmpty(),
    groupNames = optJSONObject("groupNames")?.let { values ->
        values.keys().asSequence().take(128).mapNotNull { key ->
            val gid = key.toLongOrNull() ?: return@mapNotNull null
            values.text(key)?.let { gid to it }
        }.toMap()
    }.orEmpty(),
)

internal fun JSONObject.sshJob(): LiveFileJob? {
    return LiveFileJob(
        id = text("jobId") ?: return null,
        state = text("status").orEmpty(),
        operation = text("op").orEmpty(),
        message = text("message"),
        bytes = number("bytes") ?: 0,
        total = number("total"),
        name = (text("destination") ?: text("path"))?.substringAfterLast('/'),
        source = text("path"),
        destination = text("destination"),
        updatedAt = (number("updatedAt") ?: number("updated") ?: number("created"))?.let {
            if (it < 1_000_000_000_000L) it * 1000 else it
        },
        administrator = optBoolean("administrator"),
    )
}

internal fun JSONObject.sshJobs(): List<LiveFileJob> {
    val entries = optJSONArray("jobs") ?: return emptyList()
    return (0 until minOf(entries.length(), 128)).mapNotNull { entries.optJSONObject(it)?.sshJob() }
}
