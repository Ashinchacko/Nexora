package io.nexora.mock

import android.content.res.AssetManager
import org.json.JSONObject
import java.time.Duration
import java.time.Instant

internal data class Snapshot(
    val hostName: String,
    val collectedAt: Instant,
    val cpuUsagePercent: Double?,
    val memoryUsedBytes: Long?,
    val memoryAvailableBytes: Long?,
    val filesystems: List<MountReading>,
    val services: List<ServiceReading> = emptyList(),
    val updates: UpdateReading = UpdateReading(null, null),
) {
    val missingCount: Int
        get() = listOf(cpuUsagePercent, memoryUsedBytes, memoryAvailableBytes, updates.available, updates.security).count { it == null } +
            services.count { it.status == "Unavailable" } +
            filesystems.sumOf { listOf(it.totalBytes, it.usedBytes, it.availableBytes).count { value -> value == null } }
}

internal data class ServiceReading(val name: String, val description: String, val status: String)
internal data class UpdateReading(val available: Long?, val security: Long?)

internal data class MountReading(
    val mountPath: String,
    val filesystemType: String,
    val totalBytes: Long?,
    val usedBytes: Long?,
    val availableBytes: Long?,
) {
    fun usedFraction(): Float? {
        val total = totalBytes?.takeIf { it > 0 } ?: return null
        val used = usedBytes?.takeIf { it in 0..total } ?: return null
        return (used.toDouble() / total).toFloat()
    }
}

internal fun interface SnapshotSource {
    fun load(): Snapshot
}

internal class BundledSnapshotSource(private val assets: AssetManager) : SnapshotSource {
    override fun load(): Snapshot = assets.open("nexora-snapshot-v1.json").bufferedReader().use {
        parseSnapshot(it.readText())
    }
}

internal object DemoFreshness {
    // A stable reference time keeps the sample preview the same on every device.
    private val reference = Instant.parse("2026-12-08T14:50:00Z")
    private val staleAfter = Duration.ofMinutes(15)

    fun age(at: Instant): Duration = Duration.between(at, reference).coerceAtLeast(Duration.ZERO)
    fun isStale(at: Instant): Boolean = age(at) > staleAfter
}

internal fun parseSnapshot(json: String): Snapshot {
    val root = JSONObject(json)
    require(root.getInt("schemaVersion") == 1) { "Unsupported snapshot schema" }
    val ram = root.getJSONObject("ram")
    val mounts = root.getJSONArray("filesystems")
    return Snapshot(
        hostName = root.getString("hostName"),
        collectedAt = Instant.parse(root.getString("collectedAt")),
        cpuUsagePercent = (root.opt("cpuUsagePercent") as? Number)?.toDouble()?.takeIf { it in 0.0..100.0 },
        memoryUsedBytes = ram.readBytes("usedBytes"),
        memoryAvailableBytes = ram.readBytes("availableBytes"),
        updates = root.optJSONObject("updates")?.let {
            UpdateReading(it.readBytes("available"), it.readBytes("security"))
        } ?: UpdateReading(null, null),
        services = root.optJSONArray("services")?.let { entries ->
            List(entries.length()) { index ->
                val service = entries.getJSONObject(index)
                ServiceReading(service.getString("name"), service.optString("description"),
                    service.optString("status").takeIf { it in setOf("Running", "Stopped", "Failed") } ?: "Unavailable")
            }
        }.orEmpty(),
        filesystems = List(mounts.length()) { index ->
            val mount = mounts.getJSONObject(index)
            MountReading(
                mountPath = mount.getString("mountPath"),
                filesystemType = mount.getString("filesystemType"),
                totalBytes = mount.readBytes("totalBytes"),
                usedBytes = mount.readBytes("usedBytes"),
                availableBytes = mount.readBytes("availableBytes"),
            )
        },
    )
}

private fun JSONObject.readBytes(name: String): Long? = when (val raw = opt(name)) {
    is Int, is Long -> (raw as Number).toLong().takeIf { it >= 0 }
    else -> null
}
