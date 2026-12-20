package io.nexora.mock.files.live

internal object SftpPathPolicy {
    private val privateTrees = setOf(
        "/root", "/proc", "/sys", "/dev", "/etc/nexora", "/var/lib/nexora",
        "/var/lib/nexora-data", "/run/nexora", "/run/credentials", "/etc/netbird",
        "/var/lib/netbird", "/run/netbird", "/var/lib/private", "/etc/ssl/private",
        "/etc/sudoers.d", "/etc/polkit-1", "/etc/security",
    )
    private val privateFiles = setOf("/etc/shadow", "/etc/shadow-", "/etc/gshadow", "/etc/gshadow-", "/etc/sudoers")
    private val privateNames = setOf(".ssh", ".gnupg", ".netbird", "authorized_keys", "authorized_keys2")

    fun beneath(path: String, root: String): Boolean = path == root || path.startsWith(root.trimEnd('/') + "/")

    fun allowed(path: String): Boolean {
        if (path == "/") return true
        if (!path.startsWith('/') || path.length > 2048 || path.toByteArray(Charsets.UTF_8).size > 2048) return false
        val segments = path.drop(1).split('/')
        return segments.all(::validLiveFileName) && segments.none { it in privateNames } &&
            privateTrees.none { beneath(path, it) } && path !in privateFiles &&
            !(beneath(path, "/etc/ssh") && "/ssh_host_" in path && !path.endsWith(".pub")) &&
            !(segments.last().endsWith(".key") || segments.last().endsWith(".p12") || segments.last().endsWith(".pfx"))
    }

    fun resolve(root: String, relative: String): String {
        val result = if (relative.isEmpty()) root else root.trimEnd('/') + "/" + relative
        if (!allowed(result) || !beneath(result, root)) {
            throw LiveFilesFailure("permission_denied", "This location is protected in Nexora.")
        }
        return result
    }

    fun targetFor(path: String, locations: List<LiveLocation>): FileTarget {
        val absolute = path.trimEnd('/').ifEmpty { if (path.startsWith('/')) "/" else path }
        if (!allowed(absolute)) throw LiveFilesFailure("invalid_path", "Enter an allowed absolute server path.")
        val location = locations.filter { beneath(absolute, it.mountPath) }.maxByOrNull { it.mountPath.length }
            ?: throw LiveFilesFailure("unmounted", "This path is outside the available storage locations.")
        val relative = absolute.removePrefix(location.mountPath.trimEnd('/')).trimStart('/')
        return FileTarget(location.id, relative)
    }
}
