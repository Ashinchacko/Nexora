package io.nexora.mock.files.live

internal object SftpPathPolicy {
    private val privateTrees = setOf(
        "/root", "/proc", "/sys", "/dev", "/etc/nexora", "/var/lib/nexora",
        "/var/lib/nexora-data", "/run/nexora", "/run/credentials", "/etc/netbird",
        "/var/lib/netbird", "/run/netbird", "/var/lib/private", "/etc/ssl/private",
        "/etc/sudoers.d", "/etc/polkit-1", "/etc/security", "/etc/nexora-apps.json", "/etc/ssh",
    )
    private val privateFiles = setOf("/etc/shadow", "/etc/shadow-", "/etc/gshadow", "/etc/gshadow-", "/etc/sudoers")
    private val privateNames = setOf(
        ".ssh", ".gnupg", ".netbird", ".aws", ".kube", ".gnome2_private", ".nexora-files", "nexora-apps",
        "authorized_keys", "authorized_keys2", ".netrc", ".env", ".git-credentials",
        "id_rsa", "id_dsa", "id_ed25519", "id_ecdsa",
    )
    private val privateExtensions = setOf("key", "p12", "pfx", "pem")

    private fun safeName(name: String): Boolean {
        val lower = name.lowercase(java.util.Locale.ROOT)
        return visibleSftpName(name) && lower !in privateNames &&
            !lower.startsWith(".nexora-files-") && !lower.startsWith(".env.") &&
            lower.substringAfterLast('.', "") !in privateExtensions
    }

    fun beneath(path: String, root: String): Boolean = path == root || path.startsWith(root.trimEnd('/') + "/")

    fun allowed(path: String): Boolean {
        if (path == "/") return true
        if (!path.startsWith('/') || path.length > 2048 || path.toByteArray(Charsets.UTF_8).size > 2048) return false
        val segments = path.drop(1).split('/')
        return segments.all(::safeName) && privateTrees.none { beneath(path, it) } && path !in privateFiles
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

internal fun visibleSftpName(name: String): Boolean =
    name.isNotEmpty() && name != "." && name != ".." &&
        name.none { it == '/' || it == '\uFFFD' || it.isISOControl() } &&
        Charsets.UTF_8.newEncoder().canEncode(name) && name.toByteArray(Charsets.UTF_8).size <= 255
