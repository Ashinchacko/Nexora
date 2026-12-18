package io.nexora.mock.apps.launcher

import io.nexora.mock.apps.data.AppMode
import io.nexora.mock.apps.data.AppsCatalog
import org.json.JSONObject

/**
 * Bounded, non-executing local import manifest. A file is accepted only when it is a small
 * `nexora-app-simulation-v1` JSON object naming a real installable demo template. No contents
 * are extracted or executed; APKs, archives and source bundles are rejected.
 */
internal data class LocalManifest(
    val catalogId: String,
    val version: String,
    val mode: AppMode,
    val volumeId: String,
    val storagePath: String,
    val port: Int,
    val name: String
)

internal const val MAX_MANIFEST_BYTES = 32 * 1024

internal fun parseLocalManifest(bytes: ByteArray): LocalManifest? = runCatching {
    require(bytes.size in 1..MAX_MANIFEST_BYTES)
    val text = bytes.toString(Charsets.UTF_8)
    require(!text.startsWith("PK")) // archives are never manifests
    val o = JSONObject(text)
    require(o.getString("format") == "nexora-app-simulation-v1")
    val allowed = setOf("format", "catalogId", "version", "mode", "volumeId", "storagePath", "port", "name")
    require(o.keys().asSequence().all { it in allowed })
    val catalogId = o.getString("catalogId")
    val catalog = AppsCatalog.find(catalogId) ?: return null
    require(catalog.installable)
    val version = o.getString("version")
    require(catalog.templateVersion == version)
    val mode = AppMode.valueOf(o.getString("mode"))
    require(mode in catalog.modes)
    val port = o.getInt("port")
    require(port in 1..65535)
    val volumeId = o.getString("volumeId")
    val path = o.getString("storagePath")
    val name = o.optString("name", "").takeIf { it.isNotBlank() } ?: catalog.name
    require(name.length in 1..80 && name.none { it.code < 32 })
    LocalManifest(catalogId, version, mode, volumeId, path, port, name)
}.getOrNull()
