package io.nexora.mock.files.live

import org.json.JSONException
import org.json.JSONObject

internal enum class AdminFileOperation(val wireName: String, val reviewTitle: String) {
    CreateFolder("mkdir", "Create folder"),
    CreateFile("create", "Create file"),
    Rename("rename", "Rename"),
    Copy("copy", "Copy"),
    Move("move", "Move"),
    Delete("delete", "Permanently delete"),
    Permissions("chmod", "Change permissions"),
    Ownership("chown", "Change ownership"),
    Acl("acl", "Change access control"),
    GrantRoot("grant_root", "Grant access to mount root"),
}

internal data class AdminFileChange(
    val operation: AdminFileOperation,
    val target: FileTarget,
    val entry: LiveEntry? = null,
    val expectedIdentity: String? = null,
    val name: String? = null,
    val destinationFolder: FileTarget? = null,
    val mode: Int? = null,
    val fileMode: Int? = null,
    val ownerUid: Long? = null,
    val ownerGid: Long? = null,
    val recursive: Boolean = false,
    val aclType: String? = null,
    val aclId: Long? = null,
    val aclMode: String? = null,
)

internal data class AdminFileRequest(
    val change: AdminFileChange,
    val path: String,
    val mountId: Long,
    val identity: String? = null,
    val parentIdentity: String? = null,
    val destination: String? = null,
    val destinationMountId: Long? = null,
) {
    fun encode(id: String): ByteArray = JSONObject()
        .put("jobId", id)
        .put("op", change.operation.wireName)
        .put("path", path)
        .put("mountId", mountId)
        .apply {
            identity?.let { put("identity", it) }
            parentIdentity?.let { put("parentIdentity", it) }
            destination?.let { put("destination", it); put("destinationMountId", destinationMountId) }
            change.mode?.let { put("mode", it.toString(8).padStart(4, '0')) }
            change.fileMode?.let { put("fileMode", it.toString(8).padStart(4, '0')) }
            change.ownerUid?.let { put("ownerUid", it) }
            change.ownerGid?.let { put("ownerGid", it) }
            if (change.recursive) put("recursive", true)
            change.aclType?.let { put("aclType", it) }
            change.aclId?.let { put("aclId", it) }
            change.aclMode?.let { put("aclMode", it) }
        }.toString().toByteArray(Charsets.UTF_8)
}

private val adminRestrictedTrees = setOf(
    "/boot", "/efi", "/usr", "/etc", "/bin", "/sbin", "/opt", "/lib", "/lib64",
    "/root", "/proc", "/dev", "/sys", "/lost+found",
)
private val adminSystemCreationParents = setOf("/etc", "/opt")
private val adminSystemScratchRoots = setOf("/etc/scratch", "/opt/scratch", "/var/local")
private val adminContainerRoots = setOf(
    "/", "/home", "/tmp", "/var/tmp", "/mnt", "/media", "/run/media", "/srv", "/Storage", "/data",
)
private val adminRestrictedComponents = setOf(
    "nexora-immich", "nexorabackups", "nexora-backups", "nexora-apps", "snapshots", "containers", "backups",
    "credentials", "secrets", "passwd", "shadow", "gshadow", "sudoers", "ssh", "authorized_keys",
    "swapfile", "swap.img", "lost+found",
)

internal fun adminFolderPath(path: String): Boolean =
    SftpPathPolicy.allowed(path) &&
        (path != "/home") &&
        (adminSystemScratchRoots.any { SftpPathPolicy.beneath(path, it) } ||
            adminRestrictedTrees.none { SftpPathPolicy.beneath(path, it) } &&
            (!SftpPathPolicy.beneath(path, "/var") || SftpPathPolicy.beneath(path, "/var/tmp"))) &&
        (!SftpPathPolicy.beneath(path, "/run") || SftpPathPolicy.beneath(path, "/run/media")) &&
        path.split('/').none {
            val name = it.lowercase(java.util.Locale.ROOT)
            name.startsWith('.') || name in adminRestrictedComponents ||
                name.startsWith("ssh_host_") || name.startsWith("id_rsa") || name.startsWith("id_ed25519") ||
                name.substringAfterLast('.', "") in setOf("kdbx", "jks", "keystore")
        }

internal fun adminCreationParent(path: String): Boolean = adminFolderPath(path) || path in adminSystemCreationParents

internal fun adminItemPath(path: String): Boolean =
    adminFolderPath(path) && path !in adminContainerRoots && path != "/var/local" &&
        (!SftpPathPolicy.beneath(path, "/home") || path.count { it == '/' } > 2)

internal fun canOfferFileDeletion(kind: RemoteEntryKind, ordinary: Boolean, administrator: Boolean): Boolean =
    when (kind) {
        RemoteEntryKind.File, RemoteEntryKind.Directory -> ordinary || administrator
        RemoteEntryKind.Link -> ordinary
        RemoteEntryKind.Other -> false
    }

internal fun adminFileReply(body: String): JSONObject {
    val response = try {
        JSONObject(body)
    } catch (_: JSONException) {
        throw LiveFilesFailure("invalid_response", "The server returned an invalid administrator Files response.")
    }
    if (response.opt("ok") == true) return response
    val code = when (response.optString("code")) {
        "missing" -> "not_found"
        "invalid" -> "invalid_path"
        "readonly" -> "read_only"
        "changed" -> "file_changed"
        "denied" -> "permission_denied"
        "conflict", "protected", "busy", "unsupported", "unavailable", "space", "limit", "io" -> response.optString("code")
        else -> "invalid_response"
    }
    if (response.opt("ok") != false || code == "invalid_response") {
        throw LiveFilesFailure("invalid_response", "The server returned an invalid administrator Files response.")
    }
    throw LiveFilesFailure(code, response.optString("message").take(800)
        .ifBlank { "The server could not complete the administrator operation." })
}

internal fun JSONObject.adminFileJob(expected: LiveFileJob): LiveFileJob? =
    optJSONObject("job")?.sshJob()?.takeIf {
        it.id == expected.id && it.operation == expected.operation && it.source == expected.source &&
            it.destination == expected.destination &&
            it.state in setOf("queued", "running", "succeeded", "failed", "skipped", "interrupted")
    }?.copy(administrator = true)
