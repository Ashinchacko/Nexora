package io.nexora.mock.apps.launcher

import io.nexora.mock.apps.data.LocalAppMetadata
import io.nexora.mock.apps.data.LocalAppType

/** Classifies user-selected document metadata, not package authenticity. No extraction or execution. */
fun validateLocalAppMetadata(fileName: String, sizeBytes: Long, mimeType: String? = null, manifestBytes: ByteArray? = null): LocalAppMetadata? = runCatching {
    require(fileName.length in 1..160 && fileName.none { it.code < 32 || it in "/\\:" } && fileName != "." && fileName != "..")
    require(sizeBytes in 1..(2L * 1024 * 1024 * 1024))
    val lower = fileName.lowercase(java.util.Locale.ROOT)
    val type = when {
        lower.endsWith(".apk") -> {
            require(mimeType == null || mimeType in setOf("application/vnd.android.package-archive", "application/octet-stream"))
            LocalAppType.AndroidApk
        }
        lower.endsWith(".pkg.tar.zst") || lower.endsWith(".pkg.tar.xz") || lower.endsWith(".pkg.tar.gz") || lower.endsWith(".pkg.tar") -> {
            require(mimeType == null || mimeType in setOf("application/octet-stream", "application/zstd", "application/x-zstd", "application/x-xz", "application/gzip", "application/x-tar"))
            LocalAppType.ArchPackage
        }
        lower.endsWith(".json") -> {
            val bytes = requireNotNull(manifestBytes)
            require(sizeBytes == bytes.size.toLong() && parseLocalManifest(bytes) != null)
            LocalAppType.NexoraManifest
        }
        else -> error("Unsupported local document")
    }
    LocalAppMetadata(fileName, sizeBytes, type, if (type == LocalAppType.NexoraManifest) manifestBytes!!.toString(Charsets.UTF_8) else null)
}.getOrNull()
