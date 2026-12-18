package io.nexora.mock.apps.data

/** Display metadata only. Never contains a filesystem path or executable package bytes. */
enum class LocalAppType { AndroidApk, ArchPackage, NexoraManifest }
data class LocalAppMetadata internal constructor(
    val fileName: String,
    val sizeBytes: Long,
    val type: LocalAppType,
    val manifestText: String? = null
)

/** Opaque app-private identifier, not a content URI, URL or filesystem path. */
fun validLocalIconKey(key: String): Boolean = key.matches(Regex("^local-icon:[a-f0-9]{64}/[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}\\.png$"))
